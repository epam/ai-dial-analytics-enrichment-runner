package com.epam.aidial.enrichment.configuration;

import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class PullPropertiesTest {

    private static final String CORE = "pull.connections.dial-core.";

    @Test
    void nothingConfiguredLeavesNoConnection() {
        PullProperties properties = bind(Map.of(CORE + "base-url", "", CORE + "api-key", ""));

        assertThat(properties.connections()).isEmpty();
        assertThat(properties.connection("dial-core")).isEmpty();
        assertThat(properties.connection(null)).isEmpty();
        assertThat(properties.maxResponseBytes()).isEqualTo(DataSize.ofMegabytes(60));
    }

    @Test
    void connectionTakesItsDefaultsAndItsSecretIsStripped() {
        PullProperties.Connection core = bind(Map.of(CORE + "base-url", "http://core:8080/api/", CORE + "api-key", "k1\n"))
                .connection("dial-core").orElseThrow();

        assertThat(core).isEqualTo(new PullProperties.Connection("http://core:8080/api", "k1", "Api-Key", Duration.ofSeconds(5),
                Duration.ofSeconds(30)));
    }

    @Test
    void keyIsNotPrinted() {
        assertThat(bind(Map.of(CORE + "base-url", "http://core", CORE + "api-key", "secret-key")).toString())
                .contains("http://core").doesNotContain("secret-key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"core:8080/api", "ftp://core", "http://", "http://user:pw@core", "http://core?x=1", "http://core#x", "not a url"})
    void malformedBaseUrlStopsTheStartupNamingTheProperty(String url) {
        assertThat(failure(Map.of(CORE + "base-url", url))).contains("pull.connections.dial-core.base-url");
    }

    @ParameterizedTest
    @CsvSource({
        "pull.connections.dial-core.api-key, a b, .api-key",
        "pull.connections.dial-core.api-key-header, Bad Header, .api-key-header",
        "pull.connections.dial-core.connect-timeout, 0s, .connect-timeout",
        "pull.connections.dial-core.request-timeout, -1s, .request-timeout",
        "pull.connections[Price].base-url, http://x, pull.connections.Price",
        "pull.max-concurrent-documents, 0, pull.max-concurrent-documents",
        "pull.max-response-bytes, 0, pull.max-response-bytes",
    })
    void otherMalformedSettingsStopTheStartup(String property, String value, String named) {
        assertThat(failure(Map.of(CORE + "base-url", "http://core", property, value))).contains(named).doesNotContain("a b");
    }

    private static String failure(Map<String, String> settings) {
        return ExceptionUtils.getRootCauseMessage(catchThrowable(() -> bind(settings)));
    }

    private static PullProperties bind(Map<String, String> settings) {
        Map<String, String> all = new HashMap<>(Map.of("pull.max-response-bytes", "60MB", "pull.max-concurrent-documents", "1"));
        all.putAll(settings);
        return new Binder(new MapConfigurationPropertySource(all)).bind("pull", PullProperties.class).get();
    }
}
