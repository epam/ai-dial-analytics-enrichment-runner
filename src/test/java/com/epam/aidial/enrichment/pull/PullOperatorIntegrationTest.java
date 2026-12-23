package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.support.CapturingAppender;
import com.epam.aidial.enrichment.sync.PipelineSyncService;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;

import static com.epam.aidial.enrichment.pull.PullTestSupport.ADAS;
import static com.epam.aidial.enrichment.pull.PullTestSupport.CREATED;
import static com.epam.aidial.enrichment.pull.PullTestSupport.CRON;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DIGEST;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DOCUMENT;
import static com.epam.aidial.enrichment.pull.PullTestSupport.ECHO;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SOURCE;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SOURCE_KEY;
import static com.epam.aidial.enrichment.pull.PullTestSupport.answer;
import static com.epam.aidial.enrichment.pull.PullTestSupport.feed;
import static com.epam.aidial.enrichment.pull.PullTestSupport.pipeline;
import static com.epam.aidial.enrichment.pull.PullTestSupport.refusal;
import static com.epam.aidial.enrichment.pull.PullTestSupport.snapshot;
import static com.epam.aidial.enrichment.pull.PullTestSupport.source;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Run now, the dry run, the approval, the listing and the runtime view of a pull pipeline. */
@SpringBootTest
@AutoConfigureMockMvc
class PullOperatorIntegrationTest {

    private static final String NAME = "budgets-pull";
    private static final String BASE = "/v1/pipelines/" + NAME;
    private static final String PREVIEW = "{\"outcome\": \"held\",\"digest\":\"" + DIGEST
            + "\",\"changes\":[{\"after\":{\"month\":1234567890123456.123456}}]}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PipelineSyncService sync;
    @Autowired
    private PullExecutor executor;
    @Autowired
    private PullDocumentSlots slots;
    @Autowired
    private PullRunState runState;
    @Autowired
    private Scheduler scheduler;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PullTestSupport.properties(registry);
        registry.add("db-scheduler.auto-start", () -> "false");
    }

    @BeforeEach
    void reset() {
        PullTestSupport.reset();
        jdbcTemplate.execute("TRUNCATE scheduled_tasks, pipeline_cursor");
        sync.sync();
        ADAS.resetRequests();
    }

    @Test
    void runNowMovesTheNextRunToNow() throws Exception {
        synced(true);
        CapturingAppender appender = CapturingAppender.attachAtTrace();
        try {
            mockMvc.perform(post(BASE + "/pull/run")).andExpect(status().isAccepted());
            assertThat(appender.containsText("operator action: action=pull_run pipeline=" + NAME)).isTrue();
        } finally {
            appender.detach(Level.INFO);
        }
        assertThat(scheduler.getScheduledExecution(TaskInstanceId.of("pull-run", NAME)).orElseThrow().getExecutionTime())
                .isBefore(Instant.now().plusSeconds(1));
    }

    @Test
    void runNowIsRefusedWhenItCannotRun() throws Exception {
        expectError(post(BASE + "/pull/run"), 404, "not_found");
        synced(false);
        expectError(post(BASE + "/pull/run"), 409, "pipeline_stopped");
        synced(true);
        jdbcTemplate.update("UPDATE scheduled_tasks SET picked = true, picked_by = 'x', last_heartbeat = now()");
        expectError(post(BASE + "/pull/run"), 409, "pull_in_progress");
        jdbcTemplate.update("UPDATE scheduled_tasks SET picked = false, picked_by = NULL, last_heartbeat = NULL");

        snapshot(NAME, answer("pending"));
        executor.run(NAME);
        Instant dueAt = confirmDueAt();
        expectError(post(BASE + "/pull/run"), 409, "pull_confirmation_waiting")
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(dueAt.toString())));
        assertThat(confirmDueAt()).isEqualTo(dueAt);
    }

    @Test
    void dryRunAnswersAdasBytesUnderTheCallersCredentialOnly() throws Exception {
        declared(false);
        preview(okJson(PREVIEW));

        mockMvc.perform(post(BASE + "/pull/try").header("Authorization", "Bearer caller-token"))
                .andExpect(status().isOk()).andExpect(content().string(PREVIEW));

        ADAS.verify(3, anyRequestedFor(anyUrl()).withHeader("Authorization", equalTo("Bearer caller-token")).withHeader("Api-Key", absent()));
        ADAS.verify(3, anyRequestedFor(anyUrl()));
        ADAS.verify(1, postRequestedFor(anyUrl()).withRequestBody(equalTo("{\"generation\":5,\"document\":" + DOCUMENT + "}")));
        SOURCE.verify(1, getRequestedFor(anyUrl()).withHeader("Api-Key", equalTo(SOURCE_KEY)).withHeader("Authorization", absent()));
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM scheduled_tasks", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"try", "approve"})
    void withoutCallerCredentialNoneIsSent(String action) throws Exception {
        declared(true);
        preview(okJson(PREVIEW));
        snapshot(NAME, answer("applied"));

        mockMvc.perform(request(action)).andExpect(status().isOk());

        assertThat(ADAS.findAll(anyRequestedFor(anyUrl()))).isNotEmpty()
                .noneMatch(r -> r.containsHeader("Api-Key") || r.containsHeader("Authorization"));
    }

    @Test
    void sourceIsNotCalledForRefusedCallerOrUnapprovedSource() throws Exception {
        ADAS.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo(BASE + "?view=compiled"))
                .willReturn(refusal(403, "forbidden", "needs REGISTRY_READ")));
        expectError(request("try"), 403, "forbidden").andExpect(jsonPath("$.message").value("needs REGISTRY_READ"));

        declared(false);
        preview(refusal(422, "pipeline_validation_failed", "source is not in pull-sources"));
        expectError(request("try"), 422, "pipeline_validation_failed").andExpect(jsonPath("$.message").value("source is not in pull-sources"));
        preview(refusal(403, "forbidden", "needs REGISTRY_ADMIN"));
        expectError(request("try"), 403, "forbidden");

        declaration(pipeline(NAME, 5, false, CRON, CREATED, "price-list"));
        expectError(request("try"), 422, "pipeline_not_runnable")
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("price-list")));
        SOURCE.verify(0, getRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshot_format_unsupported", "snapshot_stale", "snapshot_invalid"})
    void refusalOfTheEmptyDocumentAloneLetsTheDryRunFetch(String code) throws Exception {
        declared(false);
        preview(refusal(422, code, "record 3: id"));

        expectError(request("try"), 422, code).andExpect(jsonPath("$.message").value("record 3: id"));
        SOURCE.verify(1, getRequestedFor(anyUrl()));
    }

    @Test
    void failuresHaveTheirOwnCodes() throws Exception {
        declared(true);
        preview(okJson(PREVIEW));
        source(aResponse().withStatus(403).withBody("body of the source"));
        for (String action : new String[] {"try", "approve"}) {
            expectError(request(action), 502, "pull_source_failed")
                    .andExpect(jsonPath("$.message").value("source connection 'dial-core': HTTP 403"));
        }
        SOURCE.resetRequests();
        try (PullDocumentSlots.Slot ignored = slots.take()) {
            expectError(request("try"), 429, "pull_busy");
            expectError(request("approve"), 429, "pull_busy");
        }
        SOURCE.verify(0, getRequestedFor(anyUrl()));

        ECHO.serve(null);
        preview(aResponse().withStatus(502));
        declarationRaw(aResponse().withStatus(502));
        expectError(request("try"), 503, "adas_unavailable");
        declared(true);
        expectError(request("try"), 503, "adas_contract_mismatch");
        ECHO.reset();
        sync.sync();
    }

    @Test
    void approvalPostsNewDocumentWithTheDigestAndNamesTheOperatorAction() throws Exception {
        synced(true);
        declared(true);
        snapshot(NAME, answer("held"));
        executor.run(NAME);
        ADAS.resetRequests();
        SOURCE.resetRequests();
        snapshot(NAME, answer("applied"));

        CapturingAppender appender = CapturingAppender.attachAtTrace();
        try {
            mockMvc.perform(request("approve").header("Api-Key", "caller-key")).andExpect(status().isOk())
                    .andExpect(content().string(answer("applied")));
            assertThat(appender.containsText("operator action: action=pull_approve pipeline=" + NAME + " outcome=applied principal=-")).isTrue();
            assertThat(appender.containsText(DIGEST)).isFalse();
        } finally {
            appender.detach(Level.INFO);
        }
        ADAS.verify(1, postRequestedFor(urlEqualTo(BASE + "/snapshot")).withHeader("Api-Key", equalTo("caller-key")).withRequestBody(
                equalTo("{\"generation\":5,\"confirm_digest\":\"" + DIGEST + "\",\"approve_held\":true,\"document\":" + DOCUMENT + "}")));
        SOURCE.verify(1, getRequestedFor(anyUrl()).withHeader("Api-Key", equalTo(SOURCE_KEY)));
        assertThat(runState.get(NAME).orElseThrow().outcome()).isEqualTo("applied");
    }

    @Test
    void approvalIsRefusedBeforeTheSourceIsCalledOrAsAdasRefusesIt() throws Exception {
        for (String body : new String[] {"", "{}", "{\"digest\":\" \"}"}) {
            expectError(post(BASE + "/pull/approve").contentType("application/json").content(body), 400, "bad_request");
        }
        declared(false);
        expectError(request("approve"), 409, "pipeline_stopped");
        SOURCE.verify(0, getRequestedFor(anyUrl()));

        declared(true);
        snapshot(NAME, refusal(409, "pull_in_progress", "another run"));
        expectError(request("approve"), 409, "pull_in_progress").andExpect(jsonPath("$.message").value("another run"));
        snapshot(NAME, refusal(403, "forbidden", "needs REGISTRY_ADMIN"));
        expectError(request("approve"), 403, "forbidden");
        snapshot(NAME, answer("mismatched"));
        mockMvc.perform(request("approve")).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("mismatched"));
        ADAS.verify(0, postRequestedFor(anyUrl()).withRequestBody(containing("\"approve_held\":false")));
    }

    @Test
    void listingAndRuntimeViewCoverPullPipelines() throws Exception {
        synced(true);
        mockMvc.perform(get("/v1/pipelines/cache")).andExpect(jsonPath("$.pipelines[0].kind").value("pull"))
                .andExpect(jsonPath("$.pipelines[0].trigger_kind").value("schedule"));
        view().andExpect(jsonPath("$.lane").value("pull")).andExpect(jsonPath("$.status.state").value("active"))
                .andExpect(jsonPath("$.pull.last_outcome").doesNotExist());

        snapshot(NAME, answer("held"));
        executor.run(NAME);
        view().andExpect(jsonPath("$.status.state").value("active")).andExpect(jsonPath("$.pull.last_outcome").value("held"))
                .andExpect(jsonPath("$.pull.held_by[0]").value("max_closed_percent")).andExpect(jsonPath("$.pull.counts.records").value(3))
                .andExpect(jsonPath("$.pull.confirm_at").doesNotExist());

        snapshot(NAME, answer("pending"));
        executor.run(NAME);
        view().andExpect(jsonPath("$.pull.last_outcome").value("pending"))
                .andExpect(jsonPath("$.pull.confirm_at").value(confirmDueAt().toString()))
                .andExpect(jsonPath("$.pull.digest").doesNotExist()).andExpect(jsonPath("$.progress").doesNotExist())
                .andExpect(jsonPath("$.queue").doesNotExist()).andExpect(jsonPath("$.spend_today").doesNotExist())
                .andExpect(jsonPath("$.failures").doesNotExist()).andExpect(jsonPath("$.groups").doesNotExist());

        // What a restart leaves: the waiting row, and nothing from memory.
        runState.retain(java.util.Set.of());
        view().andExpect(jsonPath("$.pull.last_outcome").doesNotExist()).andExpect(jsonPath("$.pull.confirm_at").exists());

        runState.recordFailure(NAME, "ADAS 422 snapshot_stale");
        view().andExpect(jsonPath("$.schedule.last_error").value("ADAS 422 snapshot_stale"));
        synced(false);
        view().andExpect(jsonPath("$.status.state").value("stopped"));
    }

    @Test
    void endpointsAreDescribedInOpenApi() throws Exception {
        for (String action : new String[] {"run", "try", "approve"}) {
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.paths['/v1/pipelines/{name}/pull/" + action + "'].post.summary").isNotEmpty());
        }
    }

    private ResultActions view() throws Exception {
        return mockMvc.perform(get(BASE + "/runtime")).andExpect(status().isOk());
    }

    private ResultActions expectError(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, int status,
                                      String code) throws Exception {
        return mockMvc.perform(request).andExpect(status().is(status)).andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.error").value(code)).andExpect(jsonPath("$.path").exists()).andExpect(jsonPath("$.method").value("POST"));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String action) {
        return action.equals("try") ? post(BASE + "/pull/try")
                : post(BASE + "/pull/approve").contentType("application/json").content("{\"digest\":\"" + DIGEST + "\"}");
    }

    private Instant confirmDueAt() {
        return scheduler.getScheduledExecution(TaskInstanceId.of("pull-confirm", NAME)).orElseThrow().getExecutionTime();
    }

    private void synced(boolean enabled) {
        feed(pipeline(NAME, 5, enabled));
        sync.sync();
    }

    private static void declared(boolean enabled) {
        declaration(pipeline(NAME, 5, enabled));
    }

    private static void declaration(String body) {
        declarationRaw(okJson(body));
    }

    private static void declarationRaw(ResponseDefinitionBuilder response) {
        ADAS.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(urlEqualTo(BASE + "?view=compiled")).willReturn(response));
    }

    private static void preview(ResponseDefinitionBuilder response) {
        ADAS.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo(BASE + "/snapshot/preview")).willReturn(response));
    }
}
