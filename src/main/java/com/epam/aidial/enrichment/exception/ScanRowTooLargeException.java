package com.epam.aidial.enrichment.exception;

/**
 * A scan page of a single row grew past {@code scan.max-row-bytes}: the row at the cursor is too large to hold, and
 * halving the page cannot make it smaller.
 *
 * <p>Fails the read rather than reading the row whole, because a row the heap cannot hold would end the process,
 * and the scheduler would revive the same read on the next one. Failing keeps the process up and every other
 * pipeline running. The cursor does not move, so the pipeline's scan stalls at the row, and every fire or backfill
 * batch fails the same way until an operator narrows the pipeline's inputs or raises the ceiling. In
 * {@link ErrorMessages#classify}'s curated list, so this text is what the failure line and a run's {@code last_error}
 * say.
 */
public class ScanRowTooLargeException extends RuntimeException {

    public ScanRowTooLargeException(String pipelineName, long maxRowBytes) {
        super("Scan of pipeline " + pipelineName + " stopped at a single row larger than scan.max-row-bytes ("
                + maxRowBytes + " bytes); the cursor is held. Narrow the pipeline's inputs, or raise SCAN_MAX_ROW_BYTES");
    }
}
