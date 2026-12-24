package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.AdasCompatibilityState;
import com.epam.aidial.enrichment.adas.AdasContract;
import com.epam.aidial.enrichment.adas.AdasSnapshotClient;
import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.configuration.AdasClientConfiguration;
import com.epam.aidial.enrichment.configuration.AdasProperties;
import com.epam.aidial.enrichment.configuration.JsonMapperConfiguration;
import com.epam.aidial.enrichment.configuration.PullProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A document is held once. A second JVM fetches one of nearly 60MB and posts it, with a heap that has room for one copy
 * and not for two.
 */
class PullMemoryTest {

    private static final int RECORDS = 58 * 1024;
    private static final byte[] RECORD = ("{\"id\":\"" + "x".repeat(1014) + "\"},").getBytes(StandardCharsets.UTF_8);

    @Test
    void largeDocumentIsFetchedAndPostedInHeapThatHoldsItOnce() throws Exception {
        AtomicLong received = new AtomicLong();
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/doc", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"records\":[".getBytes(StandardCharsets.UTF_8));
                for (int i = 0; i < RECORDS; i++) {
                    out.write(RECORD);
                }
                out.write("{}]}".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/v1/pipelines/p/snapshot", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                received.set(in.transferTo(OutputStream.nullOutputStream()));
            }
            byte[] answer = "{\"outcome\":\"unchanged\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(AdasContract.HEADER, AdasContract.VERSION_VALUE);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        try {
            Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx100m",
                    "-cp", System.getProperty("java.class.path"), PullMemoryTest.class.getName(),
                    "http://localhost:" + server.getAddress().getPort()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(output).isZero();
        } finally {
            server.stop(0);
        }
        assertThat(received.get()).isGreaterThan((long) RECORDS * RECORD.length).isGreaterThan(DataSize.ofMegabytes(57).toBytes());
    }

    /** The second JVM: one fetch and one post through the real clients. */
    static void main(String[] args) {
        PullSourceClient source = new PullSourceClient(new PullProperties(DataSize.ofMegabytes(60), 1,
                Map.of("s", new PullProperties.Connection(args[0], null, null, null, null))));
        AdasProperties adas = new AdasProperties(args[0], "", 5000, 60_000);
        AdasSnapshotClient client = new AdasSnapshotClient(new AdasClientConfiguration().adasSnapshotRestClient(adas, new AdasCompatibilityState()),
                null, adas, new JsonMapperConfiguration().jsonMapper());
        PullDocument document = source.fetch(new PullPipelineDto("p", "pull", true, 1, Instant.EPOCH, null,
                new PullPipelineDto.Source("s", "doc")));
        String outcome = client.post("p", 1, document, null).outcome();
        System.exit("unchanged".equals(outcome) ? 0 : 1);
    }
}
