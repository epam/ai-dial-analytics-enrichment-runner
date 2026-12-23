package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasRegistryClient;
import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.exception.ErrorMessages;
import com.epam.aidial.enrichment.observability.RunnerMetrics;
import com.github.kagkarlsson.scheduler.ScheduledExecution;
import com.github.kagkarlsson.scheduler.Scheduler;
import com.github.kagkarlsson.scheduler.task.SchedulableInstance;
import com.github.kagkarlsson.scheduler.task.TaskInstanceId;
import com.github.kagkarlsson.scheduler.task.helper.PlainScheduleAndData;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The {@code pull} half of the pipeline sync, run by {@link com.epam.aidial.enrichment.sync.PipelineSyncService} after each
 * successful read of the {@code enrich} feed. It keeps one {@code pull-run} instance per enabled pipeline and removes a
 * waiting second fetch whose declaration is no longer the one it was scheduled under.
 *
 * <p>A failure stays here: the known pipelines and their schedules are kept, and neither the {@code enrich} pipelines nor
 * readiness notice. An empty feed is applied at once, unlike the {@code enrich} one, because having no {@code pull}
 * pipeline is the ordinary case and nothing is lost by cancelling a schedule that the next poll can create again.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PullPipelineSync {

    private final AdasRegistryClient registryClient;
    private final PullAdmission admission;
    private final PullPipelineCache cache;
    private final PullRunState runState;
    private final PullRunTask runTask;
    private final Scheduler scheduler;
    private final RunnerMetrics runnerMetrics;

    /** Last refused generation per pipeline, so a persistent refusal is logged once rather than every poll. */
    private final Map<String, Long> refusedGenerations = new HashMap<>();

    /** Whether the previous poll failed, so an outage is logged when it starts and when it ends. */
    private boolean failing;

    /** Reads the feed and reconciles; never throws. */
    public void sync() {
        try {
            reconcile(registryClient.fetchPullPipelines());
            if (failing) {
                log.info("Pull pipeline sync recovered");
                failing = false;
            }
        } catch (RuntimeException e) {
            log.atLevel(failing ? Level.DEBUG : Level.WARN)
                    .log("Pull pipeline sync failed; keeping the known pull pipelines and their schedules: {}", ErrorMessages.classify(e));
            failing = true;
        }
    }

    private void reconcile(List<PullPipelineDto> pipelines) {
        Map<String, PullPipelineDto> desired = admit(pipelines);
        cancelStaleConfirmations(desired);

        Map<String, PlainScheduleAndData> existing = new HashMap<>();
        scheduler.fetchScheduledExecutionsForTask(PullRunTask.TASK_NAME, PlainScheduleAndData.class,
                execution -> existing.put(execution.getTaskInstance().getId(), dataOf(execution)));
        for (PullPipelineDto pipeline : desired.values()) {
            if (pipeline.enabled()) {
                attempt(pipeline.name(), () -> schedule(pipeline, existing));
            }
        }
        for (String name : existing.keySet()) {
            PullPipelineDto pipeline = desired.get(name);
            if (pipeline == null || !pipeline.enabled()) {
                attempt(name, () -> {
                    scheduler.cancel(TaskInstanceId.of(PullRunTask.TASK_NAME, name));
                    log.info("Pull pipeline {} {}", name, pipeline == null ? "removed" : "stopped");
                });
            }
        }

        for (PullPipelineDto previous : cache.getAll()) {
            if (!desired.containsKey(previous.name())) {
                runnerMetrics.evictPullPipeline(previous.name());
            }
        }
        cache.replaceAll(desired);
        runState.retain(desired.keySet());
    }

    private Map<String, PullPipelineDto> admit(List<PullPipelineDto> pipelines) {
        Map<String, PullPipelineDto> desired = new LinkedHashMap<>();
        Map<String, Long> refused = new HashMap<>();
        for (PullPipelineDto pipeline : pipelines) {
            String problem = admission.problem(pipeline).orElse(null);
            if (problem == null) {
                desired.put(pipeline.name(), pipeline);
                continue;
            }
            refused.put(pipeline.name(), pipeline.generation());
            if (!Objects.equals(refusedGenerations.get(pipeline.name()), pipeline.generation())) {
                log.warn("Refusing pull pipeline {} (generation {}): {}", pipeline.name(), pipeline.generation(), problem);
            }
        }
        refusedGenerations.clear();
        refusedGenerations.putAll(refused);
        runnerMetrics.setUnsupportedPullPipelines(refused.size());
        return desired;
    }

    private void schedule(PullPipelineDto pipeline, Map<String, PlainScheduleAndData> existing) {
        PlainScheduleAndData data = PullRunTask.data(pipeline);
        SchedulableInstance<PlainScheduleAndData> instance = runTask.task().schedulableInstance(pipeline.name(), data);
        if (!existing.containsKey(pipeline.name())) {
            // The listing leaves out an instance that is executing, so absent may also mean running; then nothing is
            // created, and the comparison below catches a changed cron on a later poll.
            if (scheduler.scheduleIfNotExists(instance)) {
                log.info("Pull pipeline {} scheduled: generation={}", pipeline.name(), pipeline.generation());
            }
            return;
        }
        PullPipelineDto cached = cache.get(pipeline.name());
        boolean redeclared = cached != null && (cached.generation() != pipeline.generation()
                || !Objects.equals(cached.createdAt(), pipeline.createdAt()));
        if ((redeclared || !data.equals(existing.get(pipeline.name()))) && scheduler.reschedule(instance)) {
            log.info("Pull pipeline {} rescheduled: generation={}", pipeline.name(), pipeline.generation());
        }
    }

    private void cancelStaleConfirmations(Map<String, PullPipelineDto> desired) {
        Map<String, PullConfirmation> waiting = new HashMap<>();
        scheduler.fetchScheduledExecutionsForTask(PullConfirmTask.TASK_NAME, PullConfirmation.class,
                execution -> waiting.put(execution.getTaskInstance().getId(), dataOf(execution)));
        waiting.forEach((name, confirmation) -> {
            if (confirmation == null || !confirmation.isFor(desired.get(name))) {
                attempt(name, () -> {
                    scheduler.cancel(TaskInstanceId.of(PullConfirmTask.TASK_NAME, name));
                    log.info("Pull pipeline {}: dropped the waiting second fetch, its declaration is no longer the enabled one", name);
                });
            }
        });
    }

    /** One pipeline's failure, an execution picked in the meantime included, must not stop the others; the next poll retries. */
    private static void attempt(String pipelineName, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.warn("Pull pipeline {} not reconciled at this poll: {}", pipelineName, ErrorMessages.classify(e));
        }
    }

    /** The stored data, or null when it cannot be read, which matches no declaration. */
    private static <T> T dataOf(ScheduledExecution<T> execution) {
        try {
            return execution.getData();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
