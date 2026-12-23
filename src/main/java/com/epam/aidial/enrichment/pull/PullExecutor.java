package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasCompatibilityState;
import com.epam.aidial.enrichment.adas.AdasSnapshotClient;
import com.epam.aidial.enrichment.adas.AdasWorkGate;
import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.adas.dto.SnapshotAnswer;
import com.epam.aidial.enrichment.exception.AdasContractException;
import com.epam.aidial.enrichment.exception.AdasMalformedResponseException;
import com.epam.aidial.enrichment.exception.AdasSnapshotRefusedException;
import com.epam.aidial.enrichment.exception.ErrorMessages;
import com.epam.aidial.enrichment.exception.LogSafe;
import com.epam.aidial.enrichment.exception.PipelineCacheColdException;
import com.epam.aidial.enrichment.exception.PullBusyException;
import com.epam.aidial.enrichment.exception.PullSourceException;
import com.epam.aidial.enrichment.observability.RunnerMetrics;
import com.epam.aidial.enrichment.observability.RunnerTracer;
import com.epam.aidial.enrichment.worker.WorkerMdc;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

/**
 * The scheduled runs of {@code pull} pipelines: fetch the document, post it to ADAS, and act on the decision.
 *
 * <p>ADAS decides everything about the data. What is decided here is when to ask again: a {@code pending} change is stored
 * as a {@link PullConfirmTask} row with its digest, and every other answer, and every failure, is left to the next cron
 * run. Nothing is retried within a run, since that would hold the document and a thread to gain one cron interval.
 *
 * <p>Each run leaves one log line and one count. It names ADAS's counts and guards, never the digest or anything of the
 * document.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PullExecutor {

    static final String SOURCE_FAILED = "source_failed";
    static final String REFUSED = "refused";
    static final String ADAS_FAILED = "adas_failed";
    static final String SKIPPED = "skipped";

    /** Refusals that say the runner's view is behind or another run is under way: the next feed read or run settles them. */
    private static final Set<String> SETTLED_LATER =
            Set.of("unknown_pipeline", "pipeline_conflict", "pull_declaration_changed", "pull_in_progress");

    private final PullPipelineCache cache;
    private final PullDocumentSlots slots;
    private final PullSourceClient sourceClient;
    private final AdasSnapshotClient snapshotClient;
    private final AdasCompatibilityState compatibilityState;
    private final AdasWorkGate workGate;
    private final PullConfirmTask confirmTask;
    private final PullRunState runState;
    private final RunnerMetrics runnerMetrics;
    private final RunnerTracer runnerTracer;
    private final Scheduler scheduler;
    private final Clock clock;

    /** One cron fire, or a run an operator asked for. */
    public void run(String pipelineName) {
        PullPipelineDto pipeline = cache.get(pipelineName);
        if (!cache.isPopulated()) {
            skip(pipelineName, "the pull feed has not been read yet");
        } else if (pipeline == null || !pipeline.enabled()) {
            skip(pipelineName, "the pipeline is no longer enabled");
        } else if (!compatibilityState.isCompatible()) {
            skip(pipelineName, "ADAS is incompatible with this build's contract");
        } else if (scheduler.getScheduledExecution(TaskInstanceId.of(PullConfirmTask.TASK_NAME, pipelineName)).isPresent()) {
            skip(pipelineName, "a second fetch is waiting");
        } else {
            exchange(pipeline, null);
        }
    }

    /**
     * The second fetch of a pending change. A condition the runner is waiting out is thrown as held, which keeps the row;
     * a declaration that moved on ends it without calling the source.
     */
    public void confirm(PullConfirmation confirmation) {
        String pipelineName = confirmation.getPipelineName();
        String what = "the second fetch of pull pipeline " + pipelineName;
        if (!cache.isPopulated()) {
            throw new PipelineCacheColdException(what);
        }
        PullPipelineDto pipeline = cache.get(pipelineName);
        if (!confirmation.isFor(pipeline)) {
            skip(pipelineName, "the declaration changed while the second fetch waited");
            return;
        }
        workGate.requireCompatible(what);
        exchange(pipeline, confirmation.getDigest());
    }

    private void exchange(PullPipelineDto pipeline, String confirmDigest) {
        String name = pipeline.name();
        String stage = confirmDigest == null ? "first fetch" : "second fetch";
        try (WorkerMdc.Scope ignored = WorkerMdc.scope()
                .put(WorkerMdc.PIPELINE_NAME, name)
                .put(WorkerMdc.PIPELINE_GENERATION, String.valueOf(pipeline.generation()))) {
            try {
                // The answer is acted on inside the span, so the line about it carries the run's trace id.
                runnerTracer.inSpan("enrichment.pull-run", Map.of("pipeline.name", name),
                        () -> act(pipeline, fetchAndPost(pipeline, confirmDigest), confirmDigest == null, stage));
            } catch (PullBusyException e) {
                // Not a run: it is put back in the queue and comes here again.
                throw e;
            } catch (AdasSnapshotRefusedException e) {
                if (e.getCode() != null && SETTLED_LATER.contains(e.getCode())) {
                    runnerMetrics.recordPullRun(name, REFUSED);
                    log.info("Pull run of {} ended ({}): {}; a later feed read or run settles it", name, stage, e.getMessage());
                    return;
                }
                throw failed(name, stage, e.getStatus() < 500 && e.getCode() != null ? REFUSED : ADAS_FAILED, e);
            } catch (PullSourceException e) {
                throw failed(name, stage, SOURCE_FAILED, e);
            } catch (AdasContractException e) {
                if (confirmDigest != null) {
                    // Held with its digest until ADAS matches again, so this is not the end of the run.
                    throw e;
                }
                throw failed(name, stage, ADAS_FAILED, e);
            } catch (RuntimeException e) {
                throw failed(name, stage, ADAS_FAILED, e);
            } catch (Error e) {
                failed(name, stage, ADAS_FAILED, e);
                throw e;
            }
        }
    }

    private SnapshotAnswer fetchAndPost(PullPipelineDto pipeline, String confirmDigest) {
        try (PullDocumentSlots.Slot ignored = slots.take()) {
            PullDocument document = sourceClient.fetch(pipeline);
            return snapshotClient.post(pipeline.name(), pipeline.generation(), document, confirmDigest);
        }
    }

    private void act(PullPipelineDto pipeline, SnapshotAnswer answer, boolean first, String stage) {
        String name = pipeline.name();
        SnapshotAnswer.Outcome decision = answer.decision();
        String what = "snapshot response for pipeline " + name;
        if (decision == null) {
            throw AdasMalformedResponseException.incomplete(what, "without an outcome this build knows");
        }
        boolean pending = decision == SnapshotAnswer.Outcome.PENDING;
        if (pending && (answer.digest() == null || answer.confirmAfterSeconds() == null || answer.confirmAfterSeconds() < 0)) {
            throw AdasMalformedResponseException.incomplete(what, "that is pending without a digest and a wait");
        }
        if (pending && first) {
            Instant dueAt = clock.instant().plusSeconds(answer.confirmAfterSeconds());
            scheduler.scheduleIfNotExists(confirmTask.task().instance(name, PullConfirmation.of(pipeline, answer.digest())), dueAt);
        }
        runState.recordAnswer(name, answer);
        runnerMetrics.recordPullRun(name, decision.getWire());
        Level level = switch (decision) {
            case UNCHANGED -> Level.DEBUG;
            case HELD -> Level.WARN;
            case PENDING, APPLIED, MISMATCHED -> Level.INFO;
        };
        log.atLevel(level).log("Pull run of {}: {} ({}) counts={}{}{}", name, decision.getWire(), stage, answer.counts(),
                answer.heldBy() == null ? "" : " held_by=" + answer.heldBy(),
                pending && first ? "; second fetch in " + answer.confirmAfterSeconds() + "s" : "");
    }

    private void skip(String pipelineName, String reason) {
        runnerMetrics.recordPullRun(pipelineName, SKIPPED);
        log.debug("Pull run of {} skipped: {}", pipelineName, reason);
    }

    /** Reports a failed run and answers its failure for rethrowing, so the scheduler counts it. */
    private <T extends Throwable> T failed(String pipelineName, String stage, String result, T failure) {
        String error = ErrorMessages.classify(failure);
        runState.recordFailure(pipelineName, error);
        runnerMetrics.recordPullRun(pipelineName, result);
        log.warn("Pull run of {} failed ({}, {}): {}", pipelineName, result, stage, error,
                ErrorMessages.isSelfDescribing(failure) ? null : LogSafe.loggable(failure));
        return failure;
    }
}
