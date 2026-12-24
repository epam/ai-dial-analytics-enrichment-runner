package com.epam.aidial.enrichment.configuration;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Typed binding for {@code pull} pipelines ({@code pull.*}): the bounds on the documents they fetch and the source
 * connections they name.
 *
 * @param maxResponseBytes       the largest document read from a source. Keep it below ADAS's own request limit, so a
 *                               document too large is refused here rather than part-way through a post
 * @param maxConcurrentDocuments how many documents may be in memory at once, over scheduled runs, dry runs and approvals
 * @param connections            the source connections by name. One with a blank base URL counts as not configured and is
 *                               dropped, so a connection can be declared in advance and filled in by the environment
 */
@ConfigurationProperties(prefix = "pull")
public record PullProperties(DataSize maxResponseBytes, int maxConcurrentDocuments, Map<String, Connection> connections) {

    /** The connection-name grammar, as ADAS enforces it for {@code source.connection}. */
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,63}");

    /** Refuses a malformed bound or connection at startup, where the property that holds it can be named. */
    public PullProperties {
        if (maxResponseBytes == null || maxResponseBytes.toBytes() <= 0 || maxResponseBytes.toBytes() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("pull.max-response-bytes must be a positive size below 2GB, such as 60MB; got "
                    + maxResponseBytes);
        }
        if (maxConcurrentDocuments < 1) {
            throw new IllegalArgumentException("pull.max-concurrent-documents must be at least 1; got " + maxConcurrentDocuments);
        }
        Map<String, Connection> configured = new LinkedHashMap<>();
        if (connections != null) {
            connections.forEach((name, connection) -> {
                if (!NAME.matcher(name).matches()) {
                    throw new IllegalArgumentException("pull.connections." + name + ": the name must match " + NAME.pattern());
                }
                if (connection != null && StringUtils.isNotBlank(connection.baseUrl())) {
                    connection.validate("pull.connections." + name);
                    configured.put(name, connection);
                }
            });
        }
        connections = Map.copyOf(configured);
    }

    /** The connection of that name, or empty when none is configured. */
    public Optional<Connection> connection(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(connections.get(name));
    }

    /**
     * One REST source.
     *
     * @param baseUrl        its base URL, {@code http} or {@code https}; a document's path is appended after a {@code /}
     * @param apiKey         the key sent to it, or blank to send none. Never defaults to the ADAS or DIAL credential
     * @param apiKeyHeader   the header that carries the key
     * @param connectTimeout how long connecting may take
     * @param requestTimeout how long the whole fetch may take, the body included
     */
    public record Connection(String baseUrl, String apiKey, String apiKeyHeader, Duration connectTimeout, Duration requestTimeout) {

        private static final String DEFAULT_API_KEY_HEADER = "Api-Key";
        private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
        private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);
        private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9-]+");

        public Connection {
            baseUrl = Strings.CS.removeEnd(StringUtils.strip(baseUrl), "/");
            // Stripped because a mounted secret often ends in a line break, which is not a legal header value.
            apiKey = StringUtils.strip(apiKey);
            apiKeyHeader = StringUtils.defaultIfBlank(apiKeyHeader, DEFAULT_API_KEY_HEADER);
            connectTimeout = connectTimeout == null ? DEFAULT_CONNECT_TIMEOUT : connectTimeout;
            requestTimeout = requestTimeout == null ? DEFAULT_REQUEST_TIMEOUT : requestTimeout;
        }

        private void validate(String property) {
            if (!isHttpUrl(baseUrl)) {
                throw new IllegalArgumentException(property + ".base-url must be an http or https URL with a host and without "
                        + "credentials, query or fragment");
            }
            if (!HEADER_NAME.matcher(apiKeyHeader).matches()) {
                throw new IllegalArgumentException(property + ".api-key-header is not a header name");
            }
            if (apiKey != null && !apiKey.chars().allMatch(c -> c > ' ' && c < 0x7f)) {
                throw new IllegalArgumentException(property + ".api-key holds a character a header cannot carry");
            }
            if (!connectTimeout.isPositive()) {
                throw new IllegalArgumentException(property + ".connect-timeout must be positive");
            }
            if (!requestTimeout.isPositive()) {
                throw new IllegalArgumentException(property + ".request-timeout must be positive");
            }
        }

        private static boolean isHttpUrl(String value) {
            URI uri;
            try {
                uri = URI.create(value);
            } catch (IllegalArgumentException e) {
                return false;
            }
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
        }

        @Override
        public String toString() {
            return "Connection[baseUrl=" + baseUrl + ", apiKey=" + (StringUtils.isBlank(apiKey) ? "" : "***") + ", apiKeyHeader="
                    + apiKeyHeader + ", connectTimeout=" + connectTimeout + ", requestTimeout=" + requestTimeout + "]";
        }
    }
}
