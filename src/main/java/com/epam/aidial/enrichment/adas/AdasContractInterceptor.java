package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.configuration.AdasProperties;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Applies the {@link AdasContractHandshake} to every call of the shared ADAS {@code RestClient}s.
 *
 * <p><b>One interceptor, not one check per client.</b> Every {@code adas/*Client} uses a {@code RestClient} built with it,
 * so a client added later is covered without its author being told — and places that must agree are places that can drift,
 * which the feed vocabulary fold has already demonstrated once.
 */
@Slf4j
@Component
public class AdasContractInterceptor implements ClientHttpRequestInterceptor {

    private final AdasContractHandshake handshake;

    public AdasContractInterceptor(AdasCompatibilityState compatibilityState, AdasProperties properties) {
        this.handshake = new AdasContractHandshake(compatibilityState, properties.readTimeoutMs(), log);
    }

    @Override
    public @NonNull ClientHttpResponse intercept(@NonNull HttpRequest request, byte @NonNull [] body,
                                                 @NonNull ClientHttpRequestExecution execution) throws IOException {
        return handshake.exchange(request, () -> execution.execute(request, body));
    }
}
