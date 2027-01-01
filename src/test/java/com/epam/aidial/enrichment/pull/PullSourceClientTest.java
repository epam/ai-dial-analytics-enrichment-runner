package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.configuration.PullProperties;
import com.epam.aidial.enrichment.exception.PullSourceException;
import com.epam.aidial.enrichment.support.CapturingAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PullSourceClientTest {

    private static final WireMockServer SOURCE = new WireMockServer(options().dynamicPort());
    private static final int MAX_BYTES = 200_000;
    private static final Duration TIMEOUT = Duration.ofMillis(700);

    private PullSourceClient client;

    @BeforeAll
    static void start() {
        SOURCE.start();
    }

    @AfterAll
    static void stop() {
        SOURCE.stop();
    }

    @BeforeEach
    void setUp() {
        SOURCE.resetAll();
        client = new PullSourceClient(new PullProperties(DataSize.ofBytes(MAX_BYTES), 1, Map.of(
                "core", new PullProperties.Connection(SOURCE.baseUrl() + "/api", "source-key", "X-Source-Key", null, TIMEOUT),
                "open", new PullProperties.Connection(SOURCE.baseUrl(), null, null, null, TIMEOUT),
                "gone", new PullProperties.Connection("http://localhost:1", null, null, null, TIMEOUT))));
    }

    @Test
    void documentIsFetchedFromTheConnectionWithItsOwnKey() {
        SOURCE.stubFor(get(urlEqualTo("/api/v1/limits")).willReturn(okJson("{\"a\":1}")));

        assertThat(client.fetch(pipeline("core")).size()).isEqualTo(7);
        SOURCE.verify(1, getRequestedFor(anyUrl()).withHeader("X-Source-Key", equalTo("source-key")).withHeader("Api-Key", absent()));
    }

    @Test
    void connectionWithoutKeySendsNoCredential() {
        SOURCE.stubFor(get(urlEqualTo("/v1/limits")).willReturn(okJson("{\"a\":1}")));

        client.fetch(pipeline("open"));
        SOURCE.verify(1, getRequestedFor(anyUrl()).withHeader("Api-Key", absent()).withHeader("Authorization", absent()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "<html>marker</html>", "[1]", "{\"marker\":", "{\"a\":1} marker"})
    void bodyThatIsNotOneObjectIsFailedFetch(String body) {
        assertFails(okJson(body), "not one complete JSON object");
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 302, 403, 404, 500})
    void onlySuccessWithBodyCounts(int status) {
        assertFails(aResponse().withStatus(status).withHeader("Location", SOURCE.baseUrl() + "/elsewhere").withBody("marker"),
                status == 204 ? "not one complete JSON object" : "HTTP " + status);
        SOURCE.verify(0, getRequestedFor(urlEqualTo("/elsewhere")));
    }

    @Test
    void oversizeDocumentIsRefusedWithAndWithoutContentLength() {
        String body = "{\"marker\":\"" + "x".repeat(MAX_BYTES) + "\"}";
        assertFails(okJson(body).withHeader("Content-Length", String.valueOf(body.length())), "pull.max-response-bytes");
        assertFails(okJson(body).withChunkedDribbleDelay(3, 10), "pull.max-response-bytes");
    }

    @Test
    void timeoutCoversTheWholeBody() {
        long start = System.nanoTime();
        assertFails(okJson("{\"marker\":\"" + "x".repeat(1000) + "\"}").withChunkedDribbleDelay(40, 8000), "timed out");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));

        assertFails(okJson("{}").withFixedDelay(3000), "timed out");
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "RANDOM_DATA_THEN_CLOSE", "MALFORMED_RESPONSE_CHUNK"})
    void brokenConnectionIsFailedFetch(Fault fault) {
        assertFails(aResponse().withFault(fault), "source connection 'open'");
    }

    @Test
    void unreachableSourceIsNamed() {
        assertThatThrownBy(() -> client.fetch(pipeline("gone"))).isInstanceOf(PullSourceException.class)
                .hasMessage("source connection 'gone': could not connect");
    }

    /** Every failure names its connection and nothing the source sent, in the exception and in the log. */
    private void assertFails(ResponseDefinitionBuilder response, String problem) {
        SOURCE.stubFor(get(urlEqualTo("/v1/limits")).willReturn(response));
        CapturingAppender appender = CapturingAppender.attachAtTraceEverywhere();
        try {
            assertThatThrownBy(() -> client.fetch(pipeline("open"))).isInstanceOf(PullSourceException.class).hasNoCause()
                    .hasMessageStartingWith("source connection 'open': ").hasMessageContaining(problem)
                    .message().doesNotContain("marker");
            assertThat(appender.messages().stream().filter(m -> m.startsWith("Source open GET /v1/limits"))).hasSize(1);
        } finally {
            appender.detach(Level.INFO);
        }
    }

    private static PullPipelineDto pipeline(String connection) {
        return new PullPipelineDto("p", "pull", true, 1, Instant.EPOCH, new PullPipelineDto.Trigger("schedule", "0 * * * * *"),
                new PullPipelineDto.Source(connection, "v1/limits"));
    }
}
