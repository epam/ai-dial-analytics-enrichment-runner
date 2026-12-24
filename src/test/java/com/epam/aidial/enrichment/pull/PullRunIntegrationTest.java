package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasCompatibilityState;
import com.epam.aidial.enrichment.adas.AdasContract;
import com.epam.aidial.enrichment.exception.AdasIncompatibleHoldException;
import com.epam.aidial.enrichment.exception.HeldWorkException;
import com.epam.aidial.enrichment.exception.PipelineCacheColdException;
import com.epam.aidial.enrichment.exception.PullBusyException;
import com.epam.aidial.enrichment.observability.ReadinessState;
import com.epam.aidial.enrichment.observability.RunnerTracer;
import com.epam.aidial.enrichment.support.CapturingAppender;
import com.epam.aidial.enrichment.support.EventCapture;
import com.epam.aidial.enrichment.sync.PipelineSyncService;
import com.epam.aidial.enrichment.worker.WorkerMdc;
import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.epam.aidial.enrichment.pull.PullTestSupport.ADAS;
import static com.epam.aidial.enrichment.pull.PullTestSupport.CREATED;
import static com.epam.aidial.enrichment.pull.PullTestSupport.CRON;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DIGEST;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DOCUMENT;
import static com.epam.aidial.enrichment.pull.PullTestSupport.ECHO;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SERVICE_KEY;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SOURCE;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SOURCE_KEY;
import static com.epam.aidial.enrichment.pull.PullTestSupport.answer;
import static com.epam.aidial.enrichment.pull.PullTestSupport.feed;
import static com.epam.aidial.enrichment.pull.PullTestSupport.pipeline;
import static com.epam.aidial.enrichment.pull.PullTestSupport.refusal;
import static com.epam.aidial.enrichment.pull.PullTestSupport.snapshot;
import static com.epam.aidial.enrichment.pull.PullTestSupport.source;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The pull sync, the scheduled run and the second fetch, driven directly with the scheduler switched off; ADAS and the
 * source are stubbed and the scheduler's rows are real.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PullRunIntegrationTest {

    private static final String NAME = "budgets-pull";
    private static final String SNAPSHOT = "/v1/pipelines/" + NAME + "/snapshot";

    @Autowired
    private PipelineSyncService sync;
    @Autowired
    private PullExecutor executor;
    @Autowired
    private PullPipelineCache cache;
    @Autowired
    private PullDocumentSlots slots;
    @Autowired
    private PullRunState runState;
    @Autowired
    private Scheduler scheduler;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private ReadinessState readinessState;
    @Autowired
    private AdasCompatibilityState compatibilityState;
    @Autowired
    private MockMvc mockMvc;
    @MockitoSpyBean
    private RunnerTracer runnerTracer;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PullTestSupport.properties(registry);
        registry.add("db-scheduler.auto-start", () -> "false");
    }

    @BeforeEach
    void reset() {
        PullTestSupport.reset();
        jdbcTemplate.execute("TRUNCATE scheduled_tasks, pipeline_cursor");
        compatibilityState.markCompatible();
        // From an empty feed, so no test starts with another's cached declaration.
        sync.sync();
        ADAS.resetRequests();
    }

    @Test
    void feedIsReconciledIntoSchedules() {
        feed(pipeline("a", 1, true), pipeline("b", 1, false), pipeline("c", 1, true, CRON, CREATED, "price-list"));
        sync.sync();

        assertThat(names("pull-run")).containsExactly("a");
        assertThat(cache.getAll()).extracting("name").containsExactlyInAnyOrder("a", "b");
        assertThat(meterRegistry.get("runner.pipelines.cached").gauge().value()).isEqualTo(2);
        assertThat(meterRegistry.get("runner.pipelines.stopped").gauge().value()).isEqualTo(1);
        assertThat(meterRegistry.get("runner.pipelines.unsupported").gauge().value()).isEqualTo(1);

        Instant before = run("a").getExecutionTime();
        feed(pipeline("a", 2, true, "0 0 5 * * *", CREATED, "dial-core"), pipeline("b", 1, true));
        sync.sync();
        assertThat(names("pull-run")).containsExactlyInAnyOrder("a", "b");
        assertThat(run("a").getExecutionTime()).isNotEqualTo(before);

        feed();
        sync.sync();
        assertThat(names("pull-run")).isEmpty();
        assertThat(cache.size()).isZero();
    }

    @Test
    void refusalIsLoggedOncePerGeneration() {
        CapturingAppender appender = CapturingAppender.attachAtTrace();
        try {
            feed(pipeline("c", 1, true, CRON, CREATED, "price-list"));
            sync.sync();
            sync.sync();
            assertThat(appender.messages().stream().filter(m -> m.contains("Refusing pull pipeline c") && m.contains("price-list"))).hasSize(1);
        } finally {
            appender.detach(Level.INFO);
        }
    }

    @Test
    void failingPullFeedChangesNothing() {
        synced(1, true);
        readinessState.markPipelineSyncSucceeded();
        ADAS.stubFor(get(urlPathEqualTo("/v1/pipelines")).withQueryParam("kind", equalTo("pull")).willReturn(aResponse().withStatus(500)));
        sync.sync();

        assertThat(names("pull-run")).containsExactly(NAME);
        assertThat(cache.get(NAME)).isNotNull();
        assertThat(readinessState.isPipelineSyncSucceeded()).isTrue();
    }

    @Test
    void failingEnrichFeedSkipsThePullRead() {
        ADAS.resetAll();
        ADAS.stubFor(get(urlPathEqualTo("/v1/pipelines")).willReturn(aResponse().withStatus(500)));
        sync.sync();

        ADAS.verify(0, getRequestedFor(urlPathEqualTo("/v1/pipelines")).withQueryParam("kind", equalTo("pull")));
    }

    @Test
    void backfillDoesNotKnowPullPipeline() throws Exception {
        synced(1, true);
        mockMvc.perform(post("/v1/pipelines/" + NAME + "/backfills").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("not_found"));
    }

    @Test
    void documentReachesAdasByteForByteUnderTheRunnersCredential() {
        synced(4, true);
        snapshot(NAME, answer("applied"));
        executor.run(NAME);

        var request = ADAS.findAll(postRequestedFor(urlEqualTo(SNAPSHOT))).getFirst();
        assertThat(new String(request.getBody(), StandardCharsets.UTF_8)).isEqualTo("{\"generation\":4,\"document\":" + DOCUMENT + "}");
        assertThat(request.getHeader("Api-Key")).isEqualTo(SERVICE_KEY);
        assertThat(request.getHeader(AdasContract.HEADER)).isEqualTo(AdasContract.VERSION_VALUE);
        SOURCE.verify(1, getRequestedFor(urlEqualTo("/v1/limits")).withHeader("Api-Key", equalTo(SOURCE_KEY)));
        assertThat(runs("applied")).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"unchanged, DEBUG", "applied, INFO", "mismatched, INFO", "held, WARN", "pending, INFO"})
    void eachOutcomeIsCountedAndLoggedOnce(String outcome, String level) {
        synced(1, true);
        snapshot(NAME, answer(outcome));
        double before = runs(outcome);
        EventCapture capture = EventCapture.attach();
        try {
            executor.run(NAME);
            List<String> levels = capture.events().stream()
                    .filter(e -> e.getLoggerName().equals(PullExecutor.class.getName())).map(e -> e.getLevel().name()).toList();
            assertThat(levels).isEqualTo(level.equals("DEBUG") ? List.of() : List.of(level));
        } finally {
            capture.detach();
        }
        assertThat(runs(outcome)).isEqualTo(before + 1);
        assertThat(names("pull-confirm")).hasSize(outcome.equals("pending") ? 1 : 0);
    }

    @Test
    void runHasItsSpanAndItsLinesNameThePipeline() {
        synced(6, true);
        snapshot(NAME, answer("applied"));
        EventCapture capture = EventCapture.attach();
        try {
            executor.run(NAME);
            assertThat(capture.events()).filteredOn(e -> e.getLoggerName().equals(PullExecutor.class.getName())).singleElement()
                    .satisfies(e -> {
                        assertThat(e.getContextData().<String>getValue(WorkerMdc.PIPELINE_NAME)).isEqualTo(NAME);
                        assertThat(e.getContextData().<String>getValue(WorkerMdc.PIPELINE_GENERATION)).isEqualTo("6");
                    });
        } finally {
            capture.detach();
        }
        verify(runnerTracer).inSpan(eq("enrichment.pull-run"), eq(Map.of("pipeline.name", NAME)), any(Runnable.class));
    }

    /** A disabled one reads as absent; an enabled one fails the read, so that nothing known is taken for deleted. */
    @Test
    void unparseableEntryIsSkippedOnlyWhenDisabled() {
        String broken = "{\"name\":\"broken\",\"kind\":\"pull\",\"enabled\":%s,\"generation\":\"x\",\"trigger\":7}";
        feed(broken.formatted("false"), pipeline("good", 1, true));
        sync.sync();
        assertThat(names("pull-run")).containsExactly("good");

        feed(broken.formatted("true"), pipeline("other", 1, true));
        sync.sync();
        assertThat(names("pull-run")).containsExactly("good");
        assertThat(cache.get("good")).isNotNull();
    }

    /** After a restart a due run or second fetch comes before the first read of the feed; it waits rather than being dropped. */
    @Test
    void dueRunAndSecondFetchWaitForTheFirstReadOfTheFeed() {
        pendingAtGenerationOne();
        PullConfirmation stored = (PullConfirmation) confirmation().orElseThrow().getData();
        ReflectionTestUtils.setField(cache, "pipelines", null);
        SOURCE.resetRequests();

        assertThatThrownBy(() -> executor.confirm(stored)).isInstanceOf(PipelineCacheColdException.class);
        assertThat(HeldWorkException.isHeld(catchThrowable(() -> executor.confirm(stored)))).isTrue();
        assertThatThrownBy(() -> executor.run(NAME)).isInstanceOf(PipelineCacheColdException.class);
        SOURCE.verify(0, getRequestedFor(anyUrl()));
    }

    /** The next run is moved by another cron only: moving it for a new generation would lose a run that is held or asked for. */
    @Test
    void newGenerationKeepsTheTimeOfTheNextRun() {
        synced(1, true);
        Instant asked = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        scheduler.reschedule(TaskInstanceId.of("pull-run", NAME), asked);

        synced(2, true);

        assertThat(run(NAME).getExecutionTime()).isEqualTo(asked);
        assertThat(cache.get(NAME).generation()).isEqualTo(2);
    }

    @Test
    void runThatFindsNoRoomLeavesNoSpanCountOrError() {
        synced(1, true);
        double before = runsOfAnyResult();
        try (PullDocumentSlots.Slot ignored = slots.take()) {
            assertThatThrownBy(() -> executor.run(NAME)).isInstanceOf(PullBusyException.class);
        }

        verify(runnerTracer, never()).inSpan(eq("enrichment.pull-run"), any(), any(Runnable.class));
        assertThat(runsOfAnyResult()).isEqualTo(before);
        assertThat(runState.get(NAME)).isEmpty();
    }

    /** A run still executing when its pipeline leaves the feed counts itself after the series were dropped. */
    @Test
    void seriesOfRunThatOutlivedItsPipelineAreDroppedAtTheNextPoll() {
        synced(1, true);
        snapshot(NAME, answer("applied"));
        executor.run(NAME);
        feed();
        sync.sync();
        assertThat(meterRegistry.find("runner.pull.runs").tags("pipeline", NAME).counters()).isEmpty();

        executor.run(NAME);
        assertThat(runs("skipped")).isEqualTo(1);
        sync.sync();
        assertThat(meterRegistry.find("runner.pull.runs").tags("pipeline", NAME).counters()).isEmpty();
    }

    @Test
    void pendingChangeIsConfirmedByNewFetch() {
        synced(3, true);
        snapshot(NAME, answer("pending"));
        executor.run(NAME);

        ScheduledExecution<Object> waiting = confirmation().orElseThrow();
        assertThat(waiting.getExecutionTime()).isCloseTo(Instant.now().plusSeconds(90), within(10, ChronoUnit.SECONDS));
        assertThat(storedConfirmation()).isEqualTo("{\"pipelineName\":\"" + NAME + "\",\"generation\":3,\"createdAt\":\"" + CREATED
                + "\",\"digest\":\"" + DIGEST + "\"}");

        // A cron fire during the wait fetches nothing and leaves the second fetch alone.
        SOURCE.resetRequests();
        executor.run(NAME);
        SOURCE.verify(0, getRequestedFor(anyUrl()));
        assertThat(confirmation().orElseThrow().getExecutionTime()).isEqualTo(waiting.getExecutionTime());

        ADAS.resetRequests();
        snapshot(NAME, answer("applied"));
        executor.confirm((PullConfirmation) waiting.getData());
        SOURCE.verify(1, getRequestedFor(anyUrl()));
        ADAS.verify(1, postRequestedFor(urlEqualTo(SNAPSHOT)).withRequestBody(
                equalTo("{\"generation\":3,\"confirm_digest\":\"" + DIGEST + "\",\"document\":" + DOCUMENT + "}")));
    }

    @Test
    void waitingFetchSurvivesUnchangedPollAndIsDroppedWithItsDeclaration() {
        for (String changed : List.of(pipeline(NAME, 1, false), pipeline(NAME, 2, true),
                pipeline(NAME, 1, true, CRON, "2026-02-02T00:00:00Z", "dial-core"), pipeline(NAME, 1, true, CRON, CREATED, "gone"),
                pipeline("other", 1, true))) {
            pendingAtGenerationOne();
            sync.sync();
            assertThat(names("pull-confirm")).containsExactly(NAME);
            PullConfirmation stored = (PullConfirmation) confirmation().orElseThrow().getData();

            feed(changed);
            sync.sync();
            assertThat(names("pull-confirm")).as(changed).isEmpty();

            // Picked just before the poll: it checks the same itself and calls nobody.
            SOURCE.resetRequests();
            ADAS.resetRequests();
            executor.confirm(stored);
            SOURCE.verify(0, getRequestedFor(anyUrl()));
            ADAS.verify(0, postRequestedFor(anyUrl()));
        }
    }

    @Test
    void incompatibleAdasHoldsTheRunAndTheSecondFetch() {
        pendingAtGenerationOne();
        PullConfirmation stored = (PullConfirmation) confirmation().orElseThrow().getData();
        scheduler.cancel(TaskInstanceId.of("pull-confirm", NAME));
        SOURCE.resetRequests();
        compatibilityState.markIncompatible("test");

        assertThatThrownBy(() -> executor.run(NAME)).isInstanceOf(AdasIncompatibleHoldException.class);
        assertThatThrownBy(() -> executor.confirm(stored)).isInstanceOf(AdasIncompatibleHoldException.class);
        SOURCE.verify(0, getRequestedFor(anyUrl()));
    }

    @Test
    void skewMetByTheFirstPostHoldsTheRunWithoutFailure() {
        synced(1, true);
        ECHO.serve("7");
        double before = runs("adas_failed");

        assertThat(HeldWorkException.isHeld(catchThrowable(() -> executor.run(NAME)))).isTrue();
        assertThat(runs("adas_failed")).isEqualTo(before);
        assertThat(runState.get(NAME)).isEmpty();
    }

    @Test
    void skewMetByTheSecondPostKeepsTheDigest() {
        pendingAtGenerationOne();
        PullConfirmation stored = (PullConfirmation) confirmation().orElseThrow().getData();
        ECHO.serve("7");

        assertThat(HeldWorkException.isHeld(catchThrowable(() -> executor.confirm(stored)))).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
        "404, unknown_pipeline, false, refused", "409, pipeline_conflict, false, refused",
        "409, pull_declaration_changed, false, refused", "409, pull_in_progress, false, refused",
        "413, payload_too_large, true, refused", "403, pipeline_access_denied, true, refused",
        "422, pipeline_validation_failed, true, refused", "422, snapshot_format_unsupported, true, refused",
        "422, snapshot_stale, true, refused", "422, snapshot_invalid, true, refused",
        "503, clickhouse_unavailable, true, adas_failed",
    })
    void refusalFailsTheRunUnlessLaterReadSettlesIt(int status, String code, boolean fails, String result) {
        synced(1, true);
        snapshot(NAME, refusal(status, code, "text of ADAS"));
        double before = runs(result);

        Throwable failure = catchThrowable(() -> executor.run(NAME));

        if (fails) {
            assertThat(failure).hasMessage("ADAS " + status + " " + code);
        } else {
            assertThat(failure).isNull();
        }
        assertThat(runs(result)).isEqualTo(before + 1);
        assertThat(names("pull-confirm")).isEmpty();
    }

    @Test
    void pendingWithoutDigestOrUnknownOutcomeIsFailure() {
        synced(1, true);
        for (String body : List.of("{\"outcome\":\"pending\"}", "{\"outcome\":\"new-word\"}", "{}", "[]", "")) {
            snapshot(NAME, okJson(body));
            assertThat(catchThrowable(() -> executor.run(NAME))).as(body).hasMessageStartingWith("ADAS returned a");
        }
        assertThat(names("pull-confirm")).isEmpty();
    }

    @Test
    void failedFetchPostsNothing() {
        synced(1, true);
        source(okJson("{\"budgets\":["));
        double before = runs("source_failed");

        assertThat(catchThrowable(() -> executor.run(NAME))).hasMessageContaining("source connection 'dial-core'");
        ADAS.verify(0, postRequestedFor(anyUrl()));
        assertThat(runs("source_failed")).isEqualTo(before + 1);

        // The slot was given back.
        source(okJson(DOCUMENT));
        snapshot(NAME, answer("unchanged"));
        executor.run(NAME);
    }

    /** Nothing of the document, and no digest, in any log record, metric, view, error or stored row, whatever happens. */
    @Test
    void nothingOfTheDocumentIsKeptOrLogged() throws Exception {
        String marker = "marker-7f3a";
        String document = "{\"budgets\":[{\"id\":\"" + marker + "\"}]}";
        CapturingAppender appender = CapturingAppender.attachAtTraceEverywhere();
        StringBuilder served = new StringBuilder();
        try {
            synced(1, true);
            source(okJson(document));
            for (String outcome : List.of("unchanged", "applied", "held", "mismatched", "pending")) {
                snapshot(NAME, answer(outcome));
                executor.run(NAME);
                served.append(view());
            }
            served.append(jdbcTemplate.queryForList("SELECT convert_from(task_data, 'UTF8') FROM scheduled_tasks", String.class));
            PullConfirmation stored = (PullConfirmation) confirmation().orElseThrow().getData();
            executor.confirm(stored);
            scheduler.cancel(TaskInstanceId.of("pull-confirm", NAME));

            snapshot(NAME, refusal(422, "snapshot_invalid", marker));
            served.append(catchThrowable(() -> executor.run(NAME))).append(view());
            snapshot(NAME, okJson("{\"outcome\":" + marker));
            served.append(catchThrowable(() -> executor.run(NAME))).append(view());
            for (var broken : List.of(okJson(document + marker), okJson("{\"" + marker), aResponse().withStatus(500).withBody(marker))) {
                source(broken);
                served.append(catchThrowable(() -> executor.run(NAME))).append(view());
                served.append(mockMvc.perform(post("/v1/pipelines/" + NAME + "/pull/try")).andReturn().getResponse().getContentAsString());
            }
            meterRegistry.getMeters().forEach(meter -> served.append(meter.getId()));

            assertThat(appender.messages()).noneMatch(m -> m != null && (m.contains(marker) || m.contains(DIGEST)));
            assertThat(appender.messages()).anyMatch(m -> m != null && m.contains("Pull run of " + NAME));
            assertThat(appender.messages()).as("DEBUG was captured").anyMatch(m -> m != null && m.startsWith("Source dial-core GET /v1/limits -> 200"));
        } finally {
            appender.detach(Level.INFO);
        }
        assertThat(served.toString()).doesNotContain(marker);
        assertThat(served.toString().replace("\"digest\":\"" + DIGEST + "\"", "")).as("the digest is only in the waiting row").doesNotContain(DIGEST);
        assertThat(view()).doesNotContain("digest");
    }

    private String view() throws Exception {
        return mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/pipelines/" + NAME + "/runtime")
                .header(HttpHeaders.ACCEPT, "application/json")).andReturn().getResponse().getContentAsString();
    }

    private void pendingAtGenerationOne() {
        synced(1, true);
        snapshot(NAME, answer("pending"));
        executor.run(NAME);
    }

    private void synced(long generation, boolean enabled) {
        feed(pipeline(NAME, generation, enabled));
        sync.sync();
    }

    private ScheduledExecution<Object> run(String name) {
        return scheduler.getScheduledExecution(TaskInstanceId.of("pull-run", name)).orElseThrow();
    }

    private Optional<ScheduledExecution<Object>> confirmation() {
        return scheduler.getScheduledExecution(TaskInstanceId.of("pull-confirm", NAME));
    }

    private String storedConfirmation() {
        return jdbcTemplate.queryForObject("SELECT convert_from(task_data, 'UTF8') FROM scheduled_tasks WHERE task_name = 'pull-confirm'", String.class);
    }

    private List<String> names(String task) {
        return jdbcTemplate.queryForList("SELECT task_instance FROM scheduled_tasks WHERE task_name = ?", String.class, task);
    }

    private double runsOfAnyResult() {
        return meterRegistry.find("runner.pull.runs").tags("pipeline", NAME).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double runs(String result) {
        Counter counter = meterRegistry.find("runner.pull.runs").tags("pipeline", NAME, "result", result).counter();
        return counter == null ? 0 : counter.count();
    }
}
