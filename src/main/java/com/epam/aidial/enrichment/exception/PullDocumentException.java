package com.epam.aidial.enrichment.exception;

import org.springframework.util.unit.DataSize;

/** Why a source's answer is not a usable document. The message never quotes the answer. */
public final class PullDocumentException extends RuntimeException {

    private PullDocumentException(String message) {
        super(message);
    }

    public static PullDocumentException status(int status) {
        return new PullDocumentException("HTTP " + status);
    }

    public static PullDocumentException tooLarge(long maxBytes) {
        return new PullDocumentException("the document is larger than pull.max-response-bytes (" + DataSize.ofBytes(maxBytes) + ")");
    }

    public static PullDocumentException notOneObject() {
        return new PullDocumentException("the body is not one complete JSON object in UTF-8");
    }
}
