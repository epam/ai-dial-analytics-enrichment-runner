package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.exception.AdasContractMismatchException;
import com.epam.aidial.enrichment.exception.AdasTransportException;
import com.epam.aidial.enrichment.support.AdasContractEcho;
import com.epam.aidial.enrichment.support.AdasWireMock;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** The handshake around a streamed request: the same verdicts the interceptor reaches on the buffering clients. */
class AdasStreamingRequestFactoryTest {

    private static final String PATH = "/v1/pipelines/p1/snapshot";
    private static final AdasContractEcho ECHO = new AdasContractEcho();
    private static final WireMockServer ADAS = AdasWireMock.server(ECHO);

    private final AdasCompatibilityState state = new AdasCompatibilityState();
    private RestClient client;

    @BeforeAll
    static void start() {
        ADAS.start();
    }

    @AfterAll
    static void stop() {
        ADAS.stop();
    }

    @BeforeEach
    void setUp() {
        ADAS.resetAll();
        ECHO.reset();
        client = RestClient.builder().baseUrl(ADAS.baseUrl())
                .requestFactory(new AdasStreamingRequestFactory(state, Duration.ofSeconds(1), Duration.ofMillis(500))).build();
    }

    @Test
    void bodyIsStreamedWithItsLengthAndTheVersion() {
        stub(okJson("{}"));

        send();

        ADAS.verify(1, postRequestedFor(urlEqualTo(PATH)).withHeader(AdasContract.HEADER, equalTo("8"))
                .withHeader("Content-Length", equalTo("7")).withRequestBody(equalTo("{\"a\":1}")));
    }

    @Test
    void missingOrOtherEchoIsIncompatibleAndMatchingOneRecovers() {
        stub(okJson("{}"));
        ECHO.serve(null);
        assertThatThrownBy(this::send).isInstanceOf(AdasContractMismatchException.class);
        ECHO.serve("7");
        assertThatThrownBy(this::send).isInstanceOf(AdasContractMismatchException.class).hasMessageContaining("7");
        assertThat(state.isCompatible()).isFalse();

        ECHO.reset();
        send();
        assertThat(state.isCompatible()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 409, 413, 422, 503})
    void refusalArrivesAsItsStatus(int status) {
        stub(aResponse().withStatus(status).withBody("{\"error\":\"x\"}"));

        assertThat(catchThrowableOfType(HttpStatusCodeException.class, this::send).getStatusCode().value()).isEqualTo(status);
        assertThat(state.isCompatible()).isTrue();
    }

    @Test
    void gatewayErrorIsNoVerdict() {
        stub(aResponse().withStatus(502));
        ECHO.serve(null);

        assertThatThrownBy(this::send).isInstanceOf(HttpStatusCodeException.class);
        assertThat(state.isCompatible()).isTrue();
    }

    @Test
    void timeoutAndResetAreTransportFailures() {
        stub(okJson("{}").withFixedDelay(2000));
        assertThatThrownBy(this::send).isInstanceOf(AdasTransportException.class).hasMessageContaining("got no answer")
                .hasMessageContaining("the next run compares the source again");
        stub(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));
        assertThatThrownBy(this::send).isInstanceOf(AdasTransportException.class);
        assertThat(state.isCompatible()).isTrue();
    }

    private static void stub(ResponseDefinitionBuilder response) {
        ADAS.stubFor(post(urlEqualTo(PATH)).willReturn(response));
    }

    private void send() {
        StreamingHttpOutputMessage.Body body = out -> out.write("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        client.post().uri(PATH).contentLength(7).body(body).retrieve().toBodilessEntity();
    }
}
