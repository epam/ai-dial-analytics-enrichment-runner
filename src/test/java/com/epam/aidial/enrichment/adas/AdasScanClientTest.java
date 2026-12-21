package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.adas.dto.ScanRequest;
import com.epam.aidial.enrichment.configuration.AdasClientConfiguration;
import com.epam.aidial.enrichment.configuration.AdasProperties;
import com.epam.aidial.enrichment.configuration.JsonMapperConfiguration;
import com.epam.aidial.enrichment.exception.AdasMalformedResponseException;
import com.epam.aidial.enrichment.exception.ErrorMessages;
import com.epam.aidial.enrichment.exception.PageTooLargeException;
import com.epam.aidial.enrichment.support.AdasWireMock;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The scan client parses a page as it streams in, bounds it by bytes, and keeps the failure types the buffered read
 * had: an ADAS rejection is still the HTTP exception the lanes classify, and a connection lost mid-body is still a
 * transport failure rather than a malformed page.
 */
class AdasScanClientTest {

    private static final String PIPELINE = "r-heavy";
    private static final String SCAN_PATH = "/v1/pipelines/" + PIPELINE + "/scan";
    private static final WireMockServer ADAS = AdasWireMock.server();

    private AdasScanClient client;

    @BeforeAll
    static void startAdas() {
        ADAS.start();
    }

    @AfterAll
    static void stopAdas() {
        ADAS.stop();
    }

    @BeforeEach
    void setUp() {
        ADAS.resetAll();
        AdasProperties properties = new AdasProperties(ADAS.baseUrl(), "", 1000, 5000);
        client = new AdasScanClient(new AdasClientConfiguration().adasRestClient(properties,
                new AdasContractInterceptor(new AdasCompatibilityState(), properties)),
                new JsonMapperConfiguration().jsonMapper());
    }

    @Test
    void pageWithinTheBudgetIsParsedAndItsSizeReported() {
        String body = page(3, 10);
        stubScan(body);

        ScanPage page = client.scanBounded(PIPELINE, new ScanRequest(null, 3), 1024 * 1024);

        assertThat(page.response().rows()).hasSize(3);
        assertThat(page.response().nextCursor()).isEqualTo("c1");
        assertThat(page.bytes()).isEqualTo(body.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    void pagePastTheBudgetIsAbandonedAndTheClientStaysUsable() {
        stubScan(page(200, 4096));

        assertThatThrownBy(() -> client.scanBounded(PIPELINE, new ScanRequest(null, 200), 64 * 1024))
                .isInstanceOf(PageTooLargeException.class);

        stubScan(page(1, 10));
        assertThat(client.scanBounded(PIPELINE, new ScanRequest(null, 1), 64 * 1024).response().rows()).hasSize(1);
    }

    @Test
    void anUnboundedReadTakesThePageWhateverItsSize() {
        stubScan(page(200, 4096));

        assertThat(client.scanBounded(PIPELINE, new ScanRequest(null, 200), AdasJsonBody.UNBOUNDED).response().rows())
                .hasSize(200);
    }

    @Test
    void anAdasRejectionIsStillTheHttpExceptionTheLanesClassify() {
        ADAS.stubFor(post(urlPathEqualTo(SCAN_PATH)).willReturn(aResponse().withStatus(422)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"status\":422,\"error\":\"pipeline_validation_failed\",\"message\":\"no\"}")));

        assertThatThrownBy(() -> client.scan(PIPELINE, null, 10))
                .isInstanceOfSatisfying(HttpClientErrorException.class, e ->
                        assertThat(ErrorMessages.classify(e)).isEqualTo("ADAS 422 pipeline_validation_failed"));
    }

    @Test
    void blankBodyIsRefusedAsEmpty() {
        stubScan("  \n");

        assertThatThrownBy(() -> client.scan(PIPELINE, null, 10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Empty scan response for pipeline " + PIPELINE);
    }

    @Test
    void bodyThatIsNotJsonIsMalformedAndQuotesNothing() {
        stubScan("{\"rows\":[NotJsonMarker]}");

        assertThatThrownBy(() -> client.scan(PIPELINE, null, 10))
                .isInstanceOf(AdasMalformedResponseException.class)
                .hasMessageContaining("scan response for pipeline " + PIPELINE)
                .hasMessageContaining("line 1")
                .hasMessageNotContaining("NotJsonMarker")
                .hasNoCause();
    }

    /**
     * ADAS's own answer, echo included, whose connection drops partway through the body. A raw socket rather than a
     * WireMock fault, because a fault response carries no echo and would be refused as a skew before the body is read.
     */
    @Test
    void connectionLostMidBodyIsTransportFailureNotMalformedPage() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            Thread responder = Thread.ofVirtual().start(() -> answerWithTruncatedBody(server));
            AdasProperties properties = new AdasProperties("http://localhost:" + server.getLocalPort(), "", 1000, 5000);
            AdasScanClient truncating = new AdasScanClient(new AdasClientConfiguration().adasRestClient(properties,
                    new AdasContractInterceptor(new AdasCompatibilityState(), properties)),
                    new JsonMapperConfiguration().jsonMapper());

            assertThatThrownBy(() -> truncating.scan(PIPELINE, null, 10))
                    .isInstanceOf(ResourceAccessException.class)
                    .isNotInstanceOf(AdasMalformedResponseException.class);
            responder.join(5000);
        }
    }

    /** Reads the request head, then promises a long body and closes after the first few bytes of it. */
    private static void answerWithTruncatedBody(ServerSocket server) {
        try (Socket socket = server.accept()) {
            BufferedReader request = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line = request.readLine();
            while (line != null && !line.isEmpty()) {
                line = request.readLine();
            }
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" + AdasContract.HEADER + ": "
                    + AdasContract.VERSION_VALUE + "\r\nContent-Length: 1000\r\n\r\n{\"rows\":[{\"event_id\":")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void stubScan(String body) {
        ADAS.stubFor(post(urlPathEqualTo(SCAN_PATH)).willReturn(okJson(body)));
    }

    /** A page of {@code rows} rows, each carrying a {@code payload} of {@code size} characters. */
    private static String page(int rows, int size) {
        StringBuilder json = new StringBuilder("{\"rows\":[");
        String payload = "x".repeat(size);
        for (int i = 0; i < rows; i++) {
            json.append(i == 0 ? "" : ",").append("{\"event_id\":\"e").append(i).append("\",\"payload\":\"")
                    .append(payload).append("\"}");
        }
        return json.append("],\"next_cursor\":\"c1\",\"has_more\":false,\"lag_seconds\":0}").toString();
    }
}
