package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.integration.PostgresContainerSupport;
import com.epam.aidial.enrichment.support.AdasContractEcho;
import com.epam.aidial.enrichment.support.AdasWireMock;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/** The stubbed ADAS and source the pull integration tests share, and the declarations and answers they exchange. */
final class PullTestSupport {

    static final AdasContractEcho ECHO = new AdasContractEcho();
    static final WireMockServer ADAS = AdasWireMock.server(ECHO);
    static final WireMockServer SOURCE = new WireMockServer(options().dynamicPort());

    static final String SERVICE_KEY = "runner-service-key";
    static final String SOURCE_KEY = "source-key";
    static final String CREATED = "2026-01-01T00:00:00Z";
    static final String CRON = "0 0 3 * * *";
    static final String DIGEST = "sha256:00000000000000000000000000000001";
    /** Numbers a parser would round or rewrite, a repeated member and non-ASCII text. */
    static final String DOCUMENT = "{\"budgets\": [{\"month\": 1234567890123456.123456, \"day\": 200.00, \"week\": 1E+2, "
            + "\"day\": 7, \"name\": \"Żółć\"}] }";

    static {
        ADAS.start();
        SOURCE.start();
    }

    private PullTestSupport() {
    }

    static void properties(DynamicPropertyRegistry registry) {
        PostgresContainerSupport.registerProperties(registry);
        registry.add("adas.base-url", ADAS::baseUrl);
        registry.add("adas.api-key", () -> SERVICE_KEY);
        registry.add("dial.api-key", () -> "dial-model-key");
        registry.add("adas.pipelines.initial-delay-ms", () -> "3600000");
        registry.add("adas.pipelines.poll-interval-ms", () -> "3600000");
        registry.add("pull.connections.dial-core.base-url", SOURCE::baseUrl);
        registry.add("pull.connections.dial-core.api-key", () -> SOURCE_KEY);
    }

    static void reset() {
        ADAS.resetAll();
        SOURCE.resetAll();
        ECHO.reset();
        ADAS.stubFor(get(urlPathEqualTo("/v1/pipelines")).willReturn(okJson("{\"pipelines\":[]}")));
        source(okJson(DOCUMENT));
    }

    /** The {@code kind=pull} feed. */
    static void feed(String... pipelines) {
        ADAS.stubFor(get(urlPathEqualTo("/v1/pipelines")).withQueryParam("kind", equalTo("pull")).withQueryParam("view", equalTo("compiled"))
                .willReturn(okJson("{\"pipelines\":[" + String.join(",", List.of(pipelines)) + "]}")));
    }

    static void source(ResponseDefinitionBuilder response) {
        SOURCE.stubFor(get(urlEqualTo("/v1/limits")).willReturn(response));
    }

    static void snapshot(String name, String response) {
        snapshot(name, okJson(response));
    }

    static void snapshot(String name, ResponseDefinitionBuilder response) {
        ADAS.stubFor(post(urlEqualTo("/v1/pipelines/" + name + "/snapshot")).willReturn(response));
    }

    static String pipeline(String name, long generation, boolean enabled) {
        return pipeline(name, generation, enabled, CRON, CREATED, "dial-core");
    }

    static String pipeline(String name, long generation, boolean enabled, String cron, String createdAt, String connection) {
        return """
                {"name":"%s","kind":"pull","enabled":%s,"generation":%d,"created_at":"%s","target":"budgets",
                 "trigger":{"kind":"schedule","cron":"%s"},
                 "source":{"connection":"%s","path":"v1/limits","records":"budgets","confirm_after":"90s"},
                 "columns":[{"column":"id","source":"id"}],"write":{"mode":"history","key":["id"]},"guards":{"allow_empty":false}}"""
                .formatted(name, enabled, generation, createdAt, cron, connection);
    }

    static String answer(String outcome) {
        return "{\"outcome\":\"" + outcome + "\",\"digest\":\"" + DIGEST + "\",\"counts\":{\"records\":3,\"open\":2,\"added\":1,\"changed\":0,"
                + "\"removed\":0,\"deferred\":0},\"rows_written\":0"
                + (outcome.equals("pending") ? ",\"confirm_after_seconds\":90" : "")
                + (outcome.equals("held") ? ",\"held_by\":[\"max_closed_percent\"]" : "") + "}";
    }

    static ResponseDefinitionBuilder refusal(int status, String code, String message) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                .withBody("{\"status\":" + status + ",\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
