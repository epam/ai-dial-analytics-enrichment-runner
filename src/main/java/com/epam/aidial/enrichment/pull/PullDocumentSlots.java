package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.configuration.PullProperties;
import com.epam.aidial.enrichment.exception.PullBusyException;
import com.epam.aidial.enrichment.worker.WorkHold;
import com.github.kagkarlsson.scheduler.task.ExecutionComplete;
import com.github.kagkarlsson.scheduler.task.ExecutionOperations;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Semaphore;

/**
 * Bounds how many documents are in memory at once. A slot is taken before the fetch and given back once ADAS has answered,
 * by scheduled runs, dry runs and approvals alike. It is never waited for: a scheduled run is put back in the queue
 * instead, so waiting costs no worker thread, and a request is refused.
 */
@Component
public class PullDocumentSlots {

    /** How long a scheduled run that found no room stays in the queue before it tries again. */
    static final Duration PUT_BACK = Duration.ofSeconds(5);

    private final Semaphore slots;

    public PullDocumentSlots(PullProperties properties) {
        this.slots = new Semaphore(properties.maxConcurrentDocuments());
    }

    /** A document's place in memory; closing it gives the place back. */
    public interface Slot extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Takes a slot.
     *
     * @throws PullBusyException when none is free
     */
    public Slot take() {
        if (!slots.tryAcquire()) {
            throw new PullBusyException();
        }
        return slots::release;
    }

    /** Puts a run that failed only for want of a slot back in the queue, and answers whether it was one. */
    static <T> boolean putBackIfBusy(ExecutionComplete complete, ExecutionOperations<T> operations) {
        if (ExceptionUtils.indexOfType(complete.getCause().orElse(null), PullBusyException.class) < 0) {
            return false;
        }
        WorkHold.hold(complete, operations, PUT_BACK);
        return true;
    }
}
