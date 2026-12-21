package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.exception.AdasMalformedResponseException;
import com.epam.aidial.enrichment.exception.PageTooLargeException;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.JacksonIOException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;

/**
 * Parses an ADAS JSON response as it streams in, for the calls whose bodies carry source rows: the scan, the group
 * rows and the dry run's trial input.
 *
 * <p><b>Why not {@code retrieve().body(String.class)}.</b> That copies the whole body into a string before the parser
 * sees it, so a page of heavy rows sits in the heap twice, once as text and once as rows. The parser reads from the
 * connection instead, and {@link ByteBudgetInputStream} counts the bytes as they pass, so a page that outgrows its
 * budget is abandoned before it is held at all.
 *
 * <p>The callers run it inside {@code exchange(...)}, which applies no status handling of its own, so the error
 * statuses are raised here with {@code createException()}: the same exceptions {@code retrieve()} raised, carrying
 * the same status, headers and ADAS error code the work lanes classify.
 */
final class AdasJsonBody {

    /** No byte budget: the body is read however large it is. */
    static final long UNBOUNDED = Long.MAX_VALUE;

    private AdasJsonBody() {
    }

    /**
     * One parsed body and the bytes it took.
     *
     * @param value the parsed body
     * @param bytes how many bytes of the body were read
     */
    record Read<T>(T value, long bytes) {
    }

    /**
     * Reads and parses one response.
     *
     * @param response the response {@code exchange(...)} hands its function
     * @param type     the body's type
     * @param maxBytes the budget, or {@link #UNBOUNDED}
     * @param what     the response, for the failure text, for example {@code "scan response for pipeline p"}
     * @throws PageTooLargeException          once the body passes {@code maxBytes}; the connection is dropped
     *                                        rather than drained
     * @throws AdasMalformedResponseException when the body is not valid JSON of {@code type}'s shape
     * @throws IllegalStateException          when the body is empty or blank
     * @throws IOException                    when the connection fails mid-body; {@code RestClient} raises it as
     *                                        the {@code ResourceAccessException} a buffered read raised
     */
    static <T> Read<T> read(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response, JsonMapper jsonMapper,
                            Class<T> type, long maxBytes, String what) throws IOException {
        if (response.getStatusCode().isError()) {
            throw response.createException();
        }
        InputStream raw = response.getBody();
        ByteBudgetInputStream counted = new ByteBudgetInputStream(raw, maxBytes);
        PushbackInputStream in = new PushbackInputStream(counted, 1);
        try {
            if (!skipToContent(in)) {
                // Not "nothing to read": ADAS answers that with an empty array. A blank body is a broken response.
                throw new IllegalStateException("Empty " + what);
            }
            return new Read<>(jsonMapper.readValue(in, type), counted.bytesRead());
        } catch (PageTooLargeException e) {
            throw abandon(raw, e);
        } catch (JacksonIOException e) {
            throw e.getCause();
        } catch (JacksonException e) {
            PageTooLargeException tooLarge = ExceptionUtils.throwableOfType(e, PageTooLargeException.class);
            if (tooLarge != null) {
                throw abandon(raw, tooLarge);
            }
            throw AdasMalformedResponseException.of(what, e);
        }
    }

    /**
     * Skips leading JSON whitespace and answers whether anything follows it, leaving the first byte of content
     * unread.
     */
    private static boolean skipToContent(PushbackInputStream in) throws IOException {
        int next = in.read();
        while (next == ' ' || next == '\t' || next == '\n' || next == '\r') {
            next = in.read();
        }
        if (next < 0) {
            return false;
        }
        in.unread(next);
        return true;
    }

    /**
     * Closes the connection's own stream before {@code RestClient} closes the response. Closing the response
     * drains the rest of the body so the connection can be reused; closing the raw stream mid-body makes the
     * connection drop the socket instead, so an oversize page is neither held nor read to its end.
     */
    private static PageTooLargeException abandon(InputStream raw, PageTooLargeException tooLarge) {
        try {
            raw.close();
        } catch (IOException | RuntimeException ignored) {
            // The page is abandoned either way; a failed close only means the connection is not reused.
        }
        return tooLarge;
    }
}
