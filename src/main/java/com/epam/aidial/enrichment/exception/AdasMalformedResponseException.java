package com.epam.aidial.enrichment.exception;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;

/**
 * ADAS answered a call with a body that is not valid JSON of the documented shape.
 *
 * <p><b>Built without its cause, on purpose.</b> The parser's own message quotes the token it could not read, and
 * the body it was reading is a source page. A cause would carry that quote into every stack trace printed for the
 * failure. The message keeps what an operator needs instead: which response, the parser's failure type, and
 * where in the body it stopped. It is in {@link ErrorMessages#classify}'s curated list, so the text survives
 * classification into a failure line or a run's {@code last_error}.
 */
public class AdasMalformedResponseException extends RuntimeException {

    private AdasMalformedResponseException(String message) {
        super(message, null, false, true);
    }

    /**
     * The failure for one response.
     *
     * @param what  the response, for example {@code "scan response for pipeline p"}
     * @param cause the parser's failure, read for its type and location only
     */
    public static AdasMalformedResponseException of(String what, JacksonException cause) {
        TokenStreamLocation location = cause.getLocation();
        String where = location == null || location == TokenStreamLocation.NA
                ? ""
                : " at line " + location.getLineNr() + ", column " + location.getColumnNr();
        return new AdasMalformedResponseException("ADAS returned a " + what + " that is not valid JSON of the "
                + "documented shape (" + cause.getClass().getSimpleName() + where + ")");
    }

    /** A response with no body where one is documented. */
    public static AdasMalformedResponseException empty(String what) {
        return new AdasMalformedResponseException("ADAS returned an empty " + what);
    }

    /** A response that parses but lacks what it is documented to say, named by {@code problem}. */
    public static AdasMalformedResponseException incomplete(String what, String problem) {
        return new AdasMalformedResponseException("ADAS returned a " + what + " " + problem);
    }
}
