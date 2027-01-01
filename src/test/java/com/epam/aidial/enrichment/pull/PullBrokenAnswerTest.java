package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasCompatibilityState;
import com.epam.aidial.enrichment.adas.AdasContract;
import com.epam.aidial.enrichment.adas.AdasContractInterceptor;
import com.epam.aidial.enrichment.adas.AdasSnapshotClient;
import com.epam.aidial.enrichment.configuration.AdasClientConfiguration;
import com.epam.aidial.enrichment.configuration.AdasProperties;
import com.epam.aidial.enrichment.configuration.JsonMapperConfiguration;
import com.epam.aidial.enrichment.configuration.PullProperties;
import com.epam.aidial.enrichment.exception.DryRunAdasUnavailableException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ADAS answers a dry run or an approval with headers and then breaks off. RestClient raises that as another type than a
 * connection that failed before the headers, and both must read as ADAS being unavailable.
 */
class PullBrokenAnswerTest {

    private static final int PROMISED_BYTES = 5000;

    private HttpServer server;
    private PullOperatorService service;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/pipelines/p", exchange -> {
            byte[] body = PullTestSupport.pipeline("p", 1, true).getBytes(StandardCharsets.UTF_8);
            answer(exchange, body, body.length);
        });
        server.createContext("/v1/pipelines/p/snapshot", exchange -> {
            exchange.getRequestBody().readAllBytes();
            answer(exchange, "{\"outcome\":".getBytes(StandardCharsets.UTF_8), PROMISED_BYTES);
        });
        server.start();

        String url = "http://localhost:" + server.getAddress().getPort();
        AdasProperties adas = new AdasProperties(url, "", 5000, 60_000);
        AdasCompatibilityState state = new AdasCompatibilityState();
        AdasClientConfiguration clients = new AdasClientConfiguration();
        PullProperties pull = new PullProperties(DataSize.ofMegabytes(1), 1,
                Map.of("dial-core", new PullProperties.Connection(url, null, null, null, null)));
        PullSourceClient source = mock(PullSourceClient.class);
        when(source.fetch(any())).thenReturn(PullDocument.EMPTY);
        service = new PullOperatorService(new PullPipelineCache(), new PullAdmission(pull), new PullDocumentSlots(pull), source,
                new AdasSnapshotClient(clients.adasSnapshotRestClient(adas, state),
                        clients.adasCallerRestClient(adas, new AdasContractInterceptor(state, adas)), adas, new JsonMapperConfiguration().jsonMapper()),
                new PullRunState(Clock.systemUTC()), null, Clock.systemUTC());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void answerThatBreaksOffIsUnavailable() {
        assertThatThrownBy(() -> service.dryRun("p", null)).isInstanceOf(DryRunAdasUnavailableException.class)
                .hasFieldOrPropertyWithValue("code", DryRunAdasUnavailableException.UNAVAILABLE);
        assertThatThrownBy(() -> service.approve("p", "sha256:0", null)).isInstanceOf(DryRunAdasUnavailableException.class)
                .hasFieldOrPropertyWithValue("code", DryRunAdasUnavailableException.UNAVAILABLE);
    }

    /** Closing before the promised length is written drops the connection. */
    private static void answer(HttpExchange exchange, byte[] body, int promised) throws IOException {
        exchange.getResponseHeaders().set(AdasContract.HEADER, AdasContract.VERSION_VALUE);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, promised);
        exchange.getResponseBody().write(body);
        exchange.getResponseBody().flush();
        exchange.close();
    }
}
