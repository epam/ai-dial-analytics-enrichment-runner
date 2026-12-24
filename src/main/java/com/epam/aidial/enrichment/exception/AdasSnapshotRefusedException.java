package com.epam.aidial.enrichment.exception;

import lombok.Getter;

/**
 * ADAS, or something in front of it, answered a {@code pull} call with an error status. The exception's own message is the
 * status and code only, so it is safe in a log, a span and the runtime view; ADAS's text is kept apart, for the person
 * whose request it answers.
 */
@Getter
public class AdasSnapshotRefusedException extends RuntimeException {

    private final int status;
    /** ADAS's error code, or null when the answer did not come from ADAS. */
    private final String code;
    private final String adasMessage;

    public AdasSnapshotRefusedException(int status, String code, String adasMessage) {
        super(code == null ? "HTTP " + status : "ADAS " + status + " " + code);
        this.status = status;
        this.code = code;
        this.adasMessage = adasMessage;
    }
}
