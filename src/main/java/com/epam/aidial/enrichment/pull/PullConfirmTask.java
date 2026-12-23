package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.worker.WorkHold;
import com.github.kagkarlsson.scheduler.task.helper.OneTimeTask;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The second fetch that confirms a pending change: one row per pipeline (instance id = pipeline name), due after the wait
 * ADAS named. Until then it is only a row, so any number of them occupy no worker thread, and a restart keeps them.
 *
 * <p>A failed second fetch is removed rather than retried, since the next cron run starts over. It is kept only for a
 * condition the runner is waiting out: no room for a document, a feed not read yet, or an incompatible ADAS.
 */
@Component
public class PullConfirmTask {

    public static final String TASK_NAME = "pull-confirm";

    private final OneTimeTask<PullConfirmation> task;

    public PullConfirmTask(ObjectProvider<PullExecutor> executor) {
        this.task = Tasks.oneTime(TASK_NAME, PullConfirmation.class)
                .onFailure((complete, operations) -> {
                    if (!PullDocumentSlots.putBackIfBusy(complete, operations)
                            && !WorkHold.holdIfHeld("the second fetch of pull pipeline " + complete.getExecution().getId(), complete, operations)) {
                        operations.stop();
                    }
                })
                .execute((instance, context) -> executor.getObject().confirm(instance.getData()));
    }

    public OneTimeTask<PullConfirmation> task() {
        return task;
    }
}
