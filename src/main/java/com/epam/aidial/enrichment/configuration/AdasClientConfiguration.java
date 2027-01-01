package com.epam.aidial.enrichment.configuration;

import com.epam.aidial.enrichment.adas.AdasCompatibilityState;
import com.epam.aidial.enrichment.adas.AdasContract;
import com.epam.aidial.enrichment.adas.AdasContractInterceptor;
import com.epam.aidial.enrichment.adas.AdasStreamingRequestFactory;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * Builds the {@link RestClient} used for all ADAS calls: the ADAS base URL, connect/read timeouts,
 * the {@code Api-Key} header and the contract handshake. Response bodies are parsed by the caller with the
 * application's Jackson 3 {@code JsonMapper} (case-insensitive enum reads, matching ADAS's lowercase enum
 * wire format), so the client itself needs no custom message converters.
 *
 * <p><b>One interceptor, so one place for the handshake.</b> All five {@code adas/*Client} classes inject this
 * bean, and the dry run's trial-input client the caller-credential twin below, which is why {@link AdasContractInterceptor} is registered here rather than in each of them: the
 * {@link AdasContract#HEADER} is then sent, and its echo verified, on every ADAS call the runner will ever
 * make — including from a client added after this was written. The one exception is the client that streams a source
 * document, since an interceptor would buffer it: {@link AdasStreamingRequestFactory} applies the same handshake there.
 */
@Configuration
public class AdasClientConfiguration {

    public static final String ADAS_REST_CLIENT = "adasRestClient";
    public static final String ADAS_CALLER_REST_CLIENT = "adasCallerRestClient";
    public static final String ADAS_SNAPSHOT_REST_CLIENT = "adasSnapshotRestClient";
    public static final String API_KEY_HEADER = "Api-Key";

    /** A snapshot is answered only once ADAS has compared and written it, so a shorter read timeout does not apply to it. */
    private static final Duration MIN_SNAPSHOT_TIMEOUT = Duration.ofSeconds(60);

    @Bean(ADAS_REST_CLIENT)
    public RestClient adasRestClient(AdasProperties properties, AdasContractInterceptor contractInterceptor) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(properties.connectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(properties.readTimeoutMs()));

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(Strings.CS.removeEnd(properties.baseUrl(), "/"))
                .requestFactory(factory)
                .requestInterceptor(contractInterceptor);
        if (StringUtils.isNotBlank(properties.apiKey())) {
            builder = builder.defaultHeader(API_KEY_HEADER, properties.apiKey());
        }
        return builder.build();
    }

    /**
     * The client that posts a {@code pull} pipeline's document. It streams the body and applies the same contract handshake
     * without an interceptor, and carries no default credential: each call names its own.
     */
    @Bean(ADAS_SNAPSHOT_REST_CLIENT)
    public RestClient adasSnapshotRestClient(AdasProperties properties, AdasCompatibilityState compatibilityState) {
        Duration readTimeout = Duration.ofMillis(properties.readTimeoutMs());
        return RestClient.builder()
                .baseUrl(Strings.CS.removeEnd(properties.baseUrl(), "/"))
                .requestFactory(new AdasStreamingRequestFactory(compatibilityState, Duration.ofMillis(properties.connectTimeoutMs()),
                        readTimeout.compareTo(MIN_SNAPSHOT_TIMEOUT) < 0 ? MIN_SNAPSHOT_TIMEOUT : readTimeout))
                .build();
    }

    /**
     * The same client without the service {@code Api-Key}: the dry run's trial-input read sends the credential of the
     * person who asked for the dry run instead, so ADAS applies that person's view rather than the runner's. Kept a
     * separate bean so no other call can lose the service credential by accident. It shares the contract interceptor,
     * so the handshake holds on this call as on every other.
     */
    @Bean(ADAS_CALLER_REST_CLIENT)
    public RestClient adasCallerRestClient(AdasProperties properties, AdasContractInterceptor contractInterceptor) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(properties.connectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(properties.readTimeoutMs()));
        return RestClient.builder()
                .baseUrl(Strings.CS.removeEnd(properties.baseUrl(), "/"))
                .requestFactory(factory)
                .requestInterceptor(contractInterceptor)
                .build();
    }
}
