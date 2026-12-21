package com.epam.aidial.enrichment.exception;

/**
 * A dry run's trial input grew past {@code scan.max-row-bytes} while it was being read, and the read was abandoned.
 * Mapped to HTTP 422 {@code trial_input_too_large}.
 *
 * <p>The dry run reads its sample on a request thread, so a sample the heap cannot hold would take the whole runner
 * down rather than fail the one request. The ceiling is the scan's row ceiling: any single row the scan can read, a
 * dry run of one row can read too.
 */
public class DryRunInputTooLargeException extends RuntimeException {

    public DryRunInputTooLargeException(String pipelineName, long maxBytes) {
        super("The dry run's trial input for pipeline " + pipelineName + " passed scan.max-row-bytes (" + maxBytes
                + " bytes) and was not read; try fewer rows with `limit`, or narrow it with `from`, `to` or `group_key`");
    }
}
