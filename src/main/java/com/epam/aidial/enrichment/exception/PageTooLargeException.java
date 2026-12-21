package com.epam.aidial.enrichment.exception;

import lombok.Getter;

/**
 * A scan page's response body grew past {@code scan.max-page-bytes} while it was being read, and the read was
 * abandoned before the page was held whole.
 *
 * <p>Not a failure of the fire: the scan asks for the same cursor again with half the row limit (see
 * {@code ScanPageReader}), so this never escapes a page read. A page of one row carries no budget at all, which
 * is what bounds the halving and keeps a single huge row from stalling its pipeline.
 */
@Getter
public class PageTooLargeException extends RuntimeException {

    /** The budget the body passed. */
    private final long maxBytes;

    public PageTooLargeException(long maxBytes) {
        super("ADAS response passed the page budget of " + maxBytes + " bytes; the read was abandoned");
        this.maxBytes = maxBytes;
    }
}
