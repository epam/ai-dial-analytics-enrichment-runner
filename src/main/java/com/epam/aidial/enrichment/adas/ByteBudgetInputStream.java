package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.exception.PageTooLargeException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Counts the bytes read through it and throws {@link PageTooLargeException} as soon as the count passes the budget.
 * The bytes past the budget are never handed to the reader, so a parser on top of it holds at most the budget's
 * worth of the body. {@link Long#MAX_VALUE} counts without a limit.
 */
final class ByteBudgetInputStream extends FilterInputStream {

    private final long maxBytes;
    private long bytesRead;

    ByteBudgetInputStream(InputStream in, long maxBytes) {
        super(in);
        this.maxBytes = maxBytes;
    }

    /** How many bytes have been read so far. */
    long bytesRead() {
        return bytesRead;
    }

    @Override
    public int read() throws IOException {
        int value = super.read();
        if (value >= 0) {
            count(1);
        }
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int read = super.read(buffer, offset, length);
        if (read > 0) {
            count(read);
        }
        return read;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = super.skip(n);
        if (skipped > 0) {
            count(skipped);
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        // A reset would rewind the count with the stream; nothing here needs one, so none is offered.
        return false;
    }

    private void count(long n) {
        bytesRead += n;
        if (bytesRead > maxBytes) {
            throw new PageTooLargeException(maxBytes);
        }
    }
}
