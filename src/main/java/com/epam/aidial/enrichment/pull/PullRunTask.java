package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.scan.ScheduleFactory;
import com.github.kagkarlsson.scheduler.task.FailureHandler;
import com.github.kagkarlsson.scheduler.task.helper.PlainScheduleAndData;
import com.github.kagkarlsson.scheduler.task.helper.RecurringTaskWithPersistentSchedule;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The recurring task of {@code pull} pipelines, one instance per enabled pipeline (instance id = pipeline name) on its own
 * cron. A run that cannot start yet (no room for a document, a feed not read yet, an incompatible ADAS) is put back rather
 * than lost; any other failure waits for the next cron fire, which starts over.
 */
@Component
public class PullRunTask {

    public static final String TASK_NAME = "pull-run";

    private final RecurringTaskWithPersistentSchedule<PlainScheduleAndData> task;

    public PullRunTask(ObjectProvider<PullExecutor> executor) {
        FailureHandler<PlainScheduleAndData> nextFire = (complete, operations) -> operations.reschedule(complete,
                ((PlainScheduleAndData) complete.getExecution().taskInstance.getData()).getSchedule().getNextExecutionTime(complete));
        this.task = Tasks.recurringWithPersistentSchedule(TASK_NAME, PlainScheduleAndData.class)
                .onFailure((complete, operations) -> {
                    if (!PullDocumentSlots.putBackIfHeld("the run of pull pipeline " + complete.getExecution().getId(), complete, operations)) {
                        nextFire.onFailure(complete, operations);
                    }
                })
                .execute((instance, context) -> executor.getObject().run(instance.getId()));
    }

    public RecurringTaskWithPersistentSchedule<PlainScheduleAndData> task() {
        return task;
    }

    /** What the pipeline's instance stores: its cron, in UTC. */
    static PlainScheduleAndData data(PullPipelineDto pipeline) {
        return new PlainScheduleAndData(ScheduleFactory.cronSchedule(pipeline.trigger().cron()), pipeline.name());
    }
}
