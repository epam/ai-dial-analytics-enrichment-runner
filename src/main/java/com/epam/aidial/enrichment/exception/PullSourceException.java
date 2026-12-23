package com.epam.aidial.enrichment.exception;

/**
 * A {@code pull} pipeline's document could not be fetched. The message names the connection and the kind of problem, never
 * anything the source sent. Mapped to {@code 502 pull_source_failed} for a dry run or an approval.
 */
public class PullSourceException extends RuntimeException {

    public PullSourceException(String connection, String problem) {
        super("source connection '" + connection + "': " + problem);
    }
}
