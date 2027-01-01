package com.epam.aidial.enrichment.exception;

/**
 * As many documents are in memory as {@code pull.max-concurrent-documents} allows. A scheduled run is put back in the queue
 * for a few seconds; a dry run or an approval is refused with {@code 429 pull_busy}.
 */
public class PullBusyException extends HeldWorkException {

    public PullBusyException() {
        super("Another source document is being handled (pull.max-concurrent-documents); try again in a moment");
    }
}
