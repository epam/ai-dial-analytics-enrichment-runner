package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.exception.PullDocumentException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.TokenStreamFactory;
import tools.jackson.core.json.JsonFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.io.SequenceInputStream;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A source's document as the bytes it sent, known to be exactly one complete JSON object in UTF-8. The bytes are held once,
 * in chunks, and only ever copied to ADAS. No value is read out of them, and {@code toString()} gives the size only.
 */
public final class PullDocument {

    /** An object with no members, for asking ADAS everything about a declaration except its document. */
    public static final PullDocument EMPTY = new PullDocument(List.of("{}".getBytes(StandardCharsets.UTF_8)), 2);

    private static final int CHUNK_BYTES = 64 * 1024;

    /** Names are neither pooled nor interned: a document's names must not outlive it. */
    private static final JsonFactory JSON = JsonFactory.builder()
            .disable(TokenStreamFactory.Feature.CANONICALIZE_PROPERTY_NAMES)
            .build();

    private final List<byte[]> chunks;
    private final long size;

    private PullDocument(List<byte[]> chunks, long size) {
        this.chunks = chunks;
        this.size = size;
    }

    /**
     * Reads a document to its end.
     *
     * @param maxBytes the most bytes to read
     * @throws PullDocumentException when the body passes {@code maxBytes}, or is not one complete JSON object in UTF-8
     * @throws IOException           when the connection fails
     */
    public static PullDocument read(InputStream in, long maxBytes) throws IOException {
        List<byte[]> chunks = new ArrayList<>();
        long size = 0;
        byte[] chunk = in.readNBytes(CHUNK_BYTES);
        while (chunk.length > 0) {
            size += chunk.length;
            if (size > maxBytes) {
                throw PullDocumentException.tooLarge(maxBytes);
            }
            chunks.add(chunk);
            chunk = in.readNBytes(CHUNK_BYTES);
        }
        PullDocument document = new PullDocument(chunks, size);
        document.requireOneObject();
        return document;
    }

    public long size() {
        return size;
    }

    public void writeTo(OutputStream out) throws IOException {
        for (byte[] chunk : chunks) {
            out.write(chunk);
        }
    }

    /**
     * Walks the document once without keeping anything. Decoded strictly as UTF-8 rather than by the parser's own
     * detection: a UTF-16 body is valid JSON to a parser that detects it, but not inside a UTF-8 request.
     */
    private void requireOneObject() {
        InputStream bytes = new SequenceInputStream(Collections.enumeration(
                chunks.stream().map(ByteArrayInputStream::new).toList()));
        Reader text = new InputStreamReader(bytes, StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT));
        try (JsonParser parser = JSON.createParser(ObjectReadContext.empty(), text)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw PullDocumentException.notOneObject();
            }
            parser.skipChildren();
            if (parser.nextToken() != null) {
                throw PullDocumentException.notOneObject();
            }
        } catch (JacksonException e) {
            // A decoding failure included. The message quotes the document, so it is dropped rather than kept as a cause.
            throw PullDocumentException.notOneObject();
        }
    }

    @Override
    public String toString() {
        return "PullDocument[size=" + size + "]";
    }
}
