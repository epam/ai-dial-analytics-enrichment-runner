package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasSnapshotClient;
import com.epam.aidial.enrichment.adas.InboundCredential;
import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.adas.dto.SnapshotAnswer;
import com.epam.aidial.enrichment.exception.AdasContractException;
import com.epam.aidial.enrichment.exception.AdasSnapshotRefusedException;
import com.epam.aidial.enrichment.exception.DryRunAdasUnavailableException;
import com.epam.aidial.enrichment.exception.ErrorMessages;
import com.epam.aidial.enrichment.exception.PipelineCacheNotReadyException;
import com.epam.aidial.enrichment.exception.PipelineNotFoundException;
import com.epam.aidial.enrichment.exception.PipelineNotRunnableException;
import com.epam.aidial.enrichment.exception.PullConflictException;
import com.epam.aidial.enrichment.observability.OperatorActionLog;
import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.exceptions.TaskInstanceCurrentlyExecutingException;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.function.Supplier;

/**
 * What an operator can do with a {@code pull} pipeline: run it now, see what a run would change, and approve a held change.
 *
 * <p>A run now is an ordinary scheduled run, under the runner's own identity. A dry run and an approval are the caller's:
 * every ADAS call they make carries the caller's credential, or none, and never the runner's. The source is always called
 * with its connection's key.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PullOperatorService {

    /**
     * How ADAS refuses an empty document once everything it checks before the document — the caller, the declaration and
     * the list of approved sources — has passed.
     */
    private static final Set<String> DOCUMENT_REFUSALS = Set.of("snapshot_format_unsupported", "snapshot_stale", "snapshot_invalid");

    private final PullPipelineCache cache;
    private final PullAdmission admission;
    private final PullDocumentSlots slots;
    private final PullSourceClient sourceClient;
    private final AdasSnapshotClient snapshotClient;
    private final PullRunState runState;
    private final Scheduler scheduler;
    private final Clock clock;

    /** Moves the pipeline's next run to now. The cron continues from there. */
    public void runNow(String pipelineName) {
        if (!cache.isPopulated()) {
            throw new PipelineCacheNotReadyException();
        }
        PullPipelineDto pipeline = cache.get(pipelineName);
        if (pipeline == null) {
            throw new PipelineNotFoundException(pipelineName);
        }
        if (!pipeline.enabled()) {
            throw PullConflictException.stopped(pipelineName);
        }
        ScheduledExecution<Object> confirmation = scheduler
                .getScheduledExecution(TaskInstanceId.of(PullConfirmTask.TASK_NAME, pipelineName)).orElse(null);
        if (confirmation != null) {
            throw confirmation.isPicked() ? PullConflictException.inProgress(pipelineName)
                    : PullConflictException.waiting(pipelineName, confirmation.getExecutionTime());
        }
        TaskInstanceId run = TaskInstanceId.of(PullRunTask.TASK_NAME, pipelineName);
        try {
            if (scheduler.getScheduledExecution(run).map(ScheduledExecution::isPicked).orElse(false)
                    || !scheduler.reschedule(run, Instant.now(clock))) {
                throw PullConflictException.inProgress(pipelineName);
            }
        } catch (TaskInstanceCurrentlyExecutingException e) {
            throw PullConflictException.inProgress(pipelineName);
        }
        OperatorActionLog.record("pull_run", pipelineName, null);
    }

    /**
     * Fetches the document and answers ADAS's preview of what it would change, as ADAS sent it. Nothing is written,
     * scheduled or cancelled.
     *
     * <p>ADAS is asked first with an empty document. A disabled pipeline may name any path, and ADAS checks the list of
     * approved sources only when a snapshot arrives, so fetching first would let its author use the connection's key on a
     * path nobody approved.
     */
    public byte[] dryRun(String pipelineName, InboundCredential caller) {
        return reachingAdas(() -> {
            PullPipelineDto pipeline = runnable(pipelineName, caller);
            requireApprovedSource(pipeline, caller);
            try (PullDocumentSlots.Slot ignored = slots.take()) {
                byte[] preview = snapshotClient.preview(pipelineName, pipeline.generation(), sourceClient.fetch(pipeline), caller);
                log.info("Pull dry run of {}: {}", pipelineName, snapshotClient.parse(pipelineName, preview).outcome());
                return preview;
            }
        });
    }

    /** Fetches the document again and posts it with the approved digest; answers ADAS's decision, as ADAS sent it. */
    public byte[] approve(String pipelineName, String digest, InboundCredential caller) {
        return reachingAdas(() -> {
            PullPipelineDto pipeline = runnable(pipelineName, caller);
            if (!pipeline.enabled()) {
                throw PullConflictException.stopped(pipelineName);
            }
            byte[] body;
            try (PullDocumentSlots.Slot ignored = slots.take()) {
                body = snapshotClient.approve(pipelineName, pipeline.generation(), sourceClient.fetch(pipeline), digest, caller);
            }
            SnapshotAnswer answer = snapshotClient.parse(pipelineName, body);
            OperatorActionLog.record("pull_approve", pipelineName, "outcome=" + answer.outcome());
            if (cache.get(pipelineName) != null) {
                runState.recordAnswer(pipelineName, answer);
            }
            return body;
        });
    }

    /** The declaration as ADAS serves it to the caller now: the cache omits drafts and may be one poll behind. */
    private PullPipelineDto runnable(String pipelineName, InboundCredential caller) {
        PullPipelineDto pipeline = snapshotClient.declaration(pipelineName, caller);
        admission.problem(pipeline).ifPresent(problem -> {
            throw new PipelineNotRunnableException(pipelineName, problem);
        });
        return pipeline;
    }

    private void requireApprovedSource(PullPipelineDto pipeline, InboundCredential caller) {
        try {
            snapshotClient.preview(pipeline.name(), pipeline.generation(), PullDocument.EMPTY, caller);
        } catch (AdasSnapshotRefusedException e) {
            if (e.getCode() == null || !DOCUMENT_REFUSALS.contains(e.getCode())) {
                throw e;
            }
        }
    }

    private static byte[] reachingAdas(Supplier<byte[]> exchange) {
        try {
            return exchange.get();
        } catch (AdasContractException e) {
            throw new DryRunAdasUnavailableException(DryRunAdasUnavailableException.CONTRACT_MISMATCH, e.getMessage(), e);
        } catch (RestClientException e) {
            // Classified, because an answer that broke off half-way is a bare RestClientException, not a ResourceAccessException.
            throw new DryRunAdasUnavailableException(DryRunAdasUnavailableException.UNAVAILABLE,
                    "ADAS gave no complete answer: " + ErrorMessages.classify(e), e);
        } catch (AdasSnapshotRefusedException e) {
            if (e.getCode() == null) {
                throw new DryRunAdasUnavailableException(DryRunAdasUnavailableException.UNAVAILABLE,
                        "ADAS answered " + e.getMessage(), e);
            }
            throw e;
        }
    }
}
