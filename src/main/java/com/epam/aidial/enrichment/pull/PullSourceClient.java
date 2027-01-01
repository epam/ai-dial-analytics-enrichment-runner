package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.configuration.PullProperties;
import com.epam.aidial.enrichment.configuration.PullProperties.Connection;
import com.epam.aidial.enrichment.exception.PullDocumentException;
import com.epam.aidial.enrichment.exception.PullSourceException;
import com.epam.aidial.enrichment.observability.CallTimingLog;
import com.epam.aidial.enrichment.observability.Elapsed;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fetches a {@code pull} pipeline's document from its source connection.
 *
 * <p>One {@code GET}, with the connection's own key and no other credential. Redirects are not followed, so the key
 * reaches no address but the configured one. The request timeout covers the answer to its last byte, so a source that
 * trickles cannot hold a worker thread, and the read stops at {@code pull.max-response-bytes}.
 *
 * <p>Every failure is a {@link PullSourceException} naming the connection and the kind of problem. An underlying message
 * is never passed on, because an HTTP client's may quote what it received.
 */
@Slf4j
@Component
public class PullSourceClient {

    private final PullProperties properties;
    private final Map<String, Source> sources = new HashMap<>();

    /** One connection with the client and call log built for it. */
    private record Source(Connection connection, JdkClientHttpRequestFactory http, CallTimingLog timing) {
    }

    public PullSourceClient(PullProperties properties) {
        this.properties = properties;
        properties.connections().forEach((name, connection) -> {
            JdkClientHttpRequestFactory http = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(connection.connectTimeout())
                    .build());
            http.setReadTimeout(connection.requestTimeout());
            http.enableCompression(false);
            sources.put(name, new Source(connection, http, new CallTimingLog(log, "Source " + name,
                    "pull.connections." + name + ".request-timeout", Math.toIntExact(connection.requestTimeout().toMillis()))));
        });
    }

    /**
     * Fetches the document {@code pipeline} names. The pipeline must have passed {@link PullAdmission}.
     *
     * @throws PullSourceException when no complete document was received, for whatever reason
     */
    public PullDocument fetch(PullPipelineDto pipeline) {
        String name = pipeline.source().connection();
        Source source = sources.get(name);
        long start = System.nanoTime();
        try {
            return fetch(source, URI.create(source.connection().baseUrl() + "/" + pipeline.source().path()));
        } catch (PullDocumentException e) {
            throw new PullSourceException(name, e.getMessage());
        } catch (IOException e) {
            throw new PullSourceException(name, problem(e, source, Elapsed.millisSince(start)));
        }
    }

    private PullDocument fetch(Source source, URI uri) throws IOException {
        ClientHttpRequest request = source.http().createRequest(uri, HttpMethod.GET);
        HttpHeaders headers = request.getHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        if (StringUtils.isNotEmpty(source.connection().apiKey())) {
            headers.set(source.connection().apiKeyHeader(), source.connection().apiKey());
        }
        long start = System.nanoTime();
        ClientHttpResponse response = source.timing().execute(request, () -> {
            try {
                return request.execute();
            } catch (IOException e) {
                throw new IOException(problem(e, source, Elapsed.millisSince(start)));
            }
        }, (failure, elapsedMs) -> {
            throw failure;
        });
        try (response) {
            boolean complete = false;
            try {
                if (!response.getStatusCode().is2xxSuccessful()) {
                    throw PullDocumentException.status(response.getStatusCode().value());
                }
                long maxBytes = properties.maxResponseBytes().toBytes();
                if (response.getHeaders().getContentLength() > maxBytes) {
                    throw PullDocumentException.tooLarge(maxBytes);
                }
                PullDocument document = PullDocument.read(response.getBody(), maxBytes);
                complete = true;
                return document;
            } finally {
                if (!complete) {
                    // Closing the response reads the rest of its body first; closing the body drops the connection.
                    response.getBody().close();
                }
            }
        }
    }

    private static String problem(IOException e, Source source, long elapsedMs) {
        if (e instanceof HttpTimeoutException || elapsedMs >= source.connection().requestTimeout().toMillis()) {
            return "timed out after " + elapsedMs + "ms";
        }
        if (e instanceof ConnectException || e instanceof UnknownHostException) {
            return "could not connect";
        }
        return e.getClass() == IOException.class && "could not connect".equals(e.getMessage()) ? e.getMessage()
                : "the connection failed before the answer was complete";
    }
}
