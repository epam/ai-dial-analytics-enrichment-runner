package com.epam.aidial.enrichment.exception;

import lombok.Getter;

import java.time.Instant;

/** A {@code pull} pipeline's state does not allow what an operator asked for. Mapped to {@code 409} under its code. */
@Getter
public final class PullConflictException extends RuntimeException {

    private final String code;

    private PullConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public static PullConflictException stopped(String pipelineName) {
        return new PullConflictException("pipeline_stopped", "Pipeline '" + pipelineName + "' is disabled in ADAS");
    }

    public static PullConflictException inProgress(String pipelineName) {
        return new PullConflictException("pull_in_progress", "A run of pipeline '" + pipelineName + "' is executing");
    }

    public static PullConflictException waiting(String pipelineName, Instant dueAt) {
        return new PullConflictException("pull_confirmation_waiting", "Pipeline '" + pipelineName
                + "' is waiting to confirm a pending change with a second fetch, due at " + dueAt);
    }
}
