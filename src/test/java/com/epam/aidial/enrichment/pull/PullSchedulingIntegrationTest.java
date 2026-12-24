package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.sync.PipelineSyncService;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.function.BooleanSupplier;

import static com.epam.aidial.enrichment.pull.PullTestSupport.ADAS;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DIGEST;
import static com.epam.aidial.enrichment.pull.PullTestSupport.DOCUMENT;
import static com.epam.aidial.enrichment.pull.PullTestSupport.SOURCE;
import static com.epam.aidial.enrichment.pull.PullTestSupport.answer;
import static com.epam.aidial.enrichment.pull.PullTestSupport.feed;
import static com.epam.aidial.enrichment.pull.PullTestSupport.pipeline;
import static com.epam.aidial.enrichment.pull.PullTestSupport.snapshot;
import static com.epam.aidial.enrichment.pull.PullTestSupport.source;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/** Pull pipelines on a running scheduler with two worker threads: what waits must wait as a row, not on a thread. */
@SpringBootTest
@DirtiesContext
class PullSchedulingIntegrationTest {

    @Autowired
    private PipelineSyncService sync;
    @Autowired
    private Scheduler scheduler;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        PullTestSupport.properties(registry);
        registry.add("db-scheduler.threads", () -> "2");
        registry.add("db-scheduler.polling-interval", () -> "200ms");
    }

    @BeforeEach
    void reset() {
        PullTestSupport.reset();
    }

    @AfterEach
    void unschedule() {
        feed();
        sync.sync();
        waitUntil(() -> count("task_name LIKE 'pull-%'") == 0);
    }

    @Test
    void threePipelinesOnOneCronRunOneAfterAnother() {
        feed(pipeline("p1", 1, true), pipeline("p2", 1, true), pipeline("p3", 1, true));
        source(okJson(DOCUMENT).withFixedDelay(600));
        for (String name : new String[] {"p1", "p2", "p3"}) {
            snapshot(name, answer("unchanged"));
        }
        sync.sync();
        Instant now = Instant.now();
        for (String name : new String[] {"p1", "p2", "p3"}) {
            scheduler.reschedule(TaskInstanceId.of("pull-run", name), now);
        }

        waitUntil(() -> ADAS.findAll(postRequestedFor(anyUrl())).size() == 3);

        // Never two at once: each fetch was logged at least one document's handling after the one before.
        var fetches = SOURCE.findAll(getRequestedFor(anyUrl())).stream().map(r -> r.getLoggedDate().toInstant()).sorted().toList();
        assertThat(fetches).hasSize(3);
        assertThat(Duration.between(fetches.get(0), fetches.get(1))).isGreaterThan(Duration.ofMillis(550));
        assertThat(Duration.between(fetches.get(1), fetches.get(2))).isGreaterThan(Duration.ofMillis(550));
        waitUntil(() -> count("task_name = 'pull-run' AND NOT picked") == 3);
        assertThat(count("task_name = 'pull-run' AND consecutive_failures > 0")).isZero();
    }

    @Test
    void waitingFetchesHoldNoThreadAndRunWhenDue() {
        feed(pipeline("w1", 1, true), pipeline("w2", 1, true), pipeline("w3", 1, true), pipeline("free", 1, true));
        sync.sync();
        for (String name : new String[] {"w1", "w2", "w3"}) {
            snapshot(name, answer("pending"));
            scheduler.reschedule(TaskInstanceId.of("pull-run", name), Instant.now());
            waitUntil(() -> count("task_name = 'pull-confirm' AND task_instance = '" + name + "'") == 1);
        }
        assertThat(count("task_name = 'pull-confirm' AND picked")).isZero();

        // More waiting than there are threads, and another pipeline still runs.
        snapshot("free", answer("applied"));
        scheduler.reschedule(TaskInstanceId.of("pull-run", "free"), Instant.now());
        waitUntil(() -> !ADAS.findAll(postRequestedFor(urlEqualTo("/v1/pipelines/free/snapshot"))).isEmpty());

        snapshot("w1", answer("applied"));
        scheduler.reschedule(TaskInstanceId.of("pull-confirm", "w1"), Instant.now());
        waitUntil(() -> count("task_name = 'pull-confirm' AND task_instance = 'w1'") == 0);
        ADAS.verify(1, postRequestedFor(urlEqualTo("/v1/pipelines/w1/snapshot")).withRequestBody(containing(DIGEST)));

        // A failed second fetch is dropped, not retried.
        source(okJson("{"));
        scheduler.reschedule(TaskInstanceId.of("pull-confirm", "w2"), Instant.now());
        waitUntil(() -> count("task_name = 'pull-confirm' AND task_instance = 'w2'") == 0);

        // An incompatible ADAS keeps it.
        source(okJson(DOCUMENT));
        PullTestSupport.ECHO.serve("7");
        scheduler.reschedule(TaskInstanceId.of("pull-confirm", "w3"), Instant.now());
        waitUntil(() -> count("task_name = 'pull-confirm' AND task_instance = 'w3' AND last_success IS NOT NULL") == 1);
        assertThat(count("task_name = 'pull-confirm' AND task_instance = 'w3' AND execution_time > now() AND consecutive_failures = 0")).isEqualTo(1);
        PullTestSupport.ECHO.reset();
    }

    /** The cron is daily, so a run left to its next fire instead of put back would be due hours from now. */
    @Test
    void runDueWhileAdasIsIncompatibleIsPutBackNotLost() {
        feed(pipeline("h1", 1, true));
        sync.sync();
        PullTestSupport.ECHO.serve("7");
        scheduler.reschedule(TaskInstanceId.of("pull-run", "h1"), Instant.now());

        waitUntil(() -> count("task_name = 'pull-run' AND task_instance = 'h1' AND NOT picked AND last_success IS NOT NULL") == 1);
        assertThat(count("task_name = 'pull-run' AND execution_time BETWEEN now() AND now() + interval '1 minute' "
                + "AND consecutive_failures = 0")).isEqualTo(1);

        PullTestSupport.ECHO.reset();
        snapshot("h1", answer("unchanged"));
        sync.sync();
        scheduler.reschedule(TaskInstanceId.of("pull-run", "h1"), Instant.now());
        waitUntil(() -> ADAS.findAll(postRequestedFor(urlEqualTo("/v1/pipelines/h1/snapshot"))).size() == 2);
    }

    private int count(String where) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM scheduled_tasks WHERE " + where, Integer.class);
    }

    private static void waitUntil(BooleanSupplier condition) {
        Instant deadline = Instant.now().plusSeconds(40);
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("condition not reached in time").isBefore(deadline);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
