package com.epam.aidial.enrichment.adas;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * A request factory for ADAS calls whose body is a whole source document: the {@link AdasContractHandshake} is applied
 * around the request instead of in an interceptor, because Spring copies a request's body into memory before it calls one.
 *
 * <p>Built on the JDK's {@link HttpClient}, which streams a body of known length and still reports a {@code 401}, neither
 * of which {@code HttpURLConnection} does together. HTTP/1.1, because an upgrade offer on a request with a large body gains
 * nothing.
 */
@Slf4j
public final class AdasStreamingRequestFactory implements ClientHttpRequestFactory {

    private final JdkClientHttpRequestFactory delegate;
    private final AdasContractHandshake handshake;

    public AdasStreamingRequestFactory(AdasCompatibilityState compatibilityState, Duration connectTimeout, Duration readTimeout) {
        this.delegate = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout)
                .build());
        this.delegate.setReadTimeout(readTimeout);
        this.handshake = new AdasContractHandshake(compatibilityState, Math.toIntExact(readTimeout.toMillis()), log);
    }

    @Override
    public @NonNull ClientHttpRequest createRequest(@NonNull URI uri, @NonNull HttpMethod httpMethod) throws IOException {
        return new HandshakingRequest(delegate.createRequest(uri, httpMethod), handshake);
    }

    /** Passes everything to the JDK request, its streamed body included, and wraps only the execution. */
    @RequiredArgsConstructor
    private static final class HandshakingRequest implements ClientHttpRequest, StreamingHttpOutputMessage {

        private final ClientHttpRequest request;
        private final AdasContractHandshake handshake;

        @Override
        public @NonNull ClientHttpResponse execute() throws IOException {
            return handshake.exchange(request, request::execute);
        }

        @Override
        public void setBody(@NonNull Body body) {
            ((StreamingHttpOutputMessage) request).setBody(body);
        }

        @Override
        public @NonNull OutputStream getBody() throws IOException {
            return request.getBody();
        }

        @Override
        public @NonNull HttpHeaders getHeaders() {
            return request.getHeaders();
        }

        @Override
        public @NonNull HttpMethod getMethod() {
            return request.getMethod();
        }

        @Override
        public @NonNull URI getURI() {
            return request.getURI();
        }

        @Override
        public @NonNull Map<String, Object> getAttributes() {
            return request.getAttributes();
        }
    }
}
