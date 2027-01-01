package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.exception.PullDocumentException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PullDocumentTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        " \n{\"month\": 1234567890123456.123456, \"day\": 200.00, \"week\": 1E+2}\n ",
        "{\"a\":1,\"a\":2,\"name\":\"Żółć \\u0041 \\/\",\"x\":{\"y\":[[],{}]}}",
    })
    void objectKeepsItsBytes(String json) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PullDocument document = read(json.getBytes(StandardCharsets.UTF_8));
        document.writeTo(out);

        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(json);
        assertThat(document.size()).isEqualTo(out.size());
    }

    @Test
    void objectSpanningManyChunksKeepsItsBytes() throws IOException {
        // Two-byte characters at an odd offset, so some of them are split between chunks.
        String json = "{\"k\":\"" + "é".repeat(200_000) + "\"}";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        read(json.getBytes(StandardCharsets.UTF_8)).writeTo(out);

        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "", "  ", "[]", "[{\"secret\":1}]", "\"secret\"", "null", "<html>secret</html>",
        "{\"secret\":", "{\"a\":\"secret", "{\"a\":{\"b\":1}", "{\"a\":1}}", "{\"a\":1} secret", "{\"a\":1}{\"b\":2}",
        "{\"a\":1},\"approve_held\":true,\"x\":{}", "{\"a\":NaN}", "{\"a\":01}", "{'a':1}", "{\"a\":1,}", "\uFEFF{\"a\":1}",
    })
    void anythingElseIsRefusedWithoutQuotingIt(String body) {
        assertRefused(body.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTF-16", "UTF-16LE", "UTF-32", "ISO-8859-1"})
    void otherEncodingsAreRefused(String charset) {
        assertRefused("{\"secret\":\"é\"}".getBytes(Charset.forName(charset)));
    }

    @Test
    void readingStopsAtTheLimit() throws IOException {
        byte[] exact = "{\"a\":1}".getBytes(StandardCharsets.UTF_8);

        assertThat(PullDocument.read(new ByteArrayInputStream(exact), exact.length).size()).isEqualTo(exact.length);
        assertThatThrownBy(() -> PullDocument.read(new ByteArrayInputStream(exact), exact.length - 1))
                .isInstanceOf(PullDocumentException.class).hasMessageContaining("pull.max-response-bytes");
    }

    private static void assertRefused(byte[] body) {
        assertThatThrownBy(() -> read(body)).isInstanceOf(PullDocumentException.class).hasNoCause()
                .hasMessage("the body is not one complete JSON object in UTF-8");
    }

    private static PullDocument read(byte[] body) throws IOException {
        return PullDocument.read(new ByteArrayInputStream(body), 10_000_000);
    }
}
