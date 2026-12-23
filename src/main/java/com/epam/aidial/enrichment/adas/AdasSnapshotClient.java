package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.adas.dto.SnapshotAnswer;
import com.epam.aidial.enrichment.configuration.AdasClientConfiguration;
import com.epam.aidial.enrichment.configuration.AdasProperties;
import com.epam.aidial.enrichment.exception.AdasMalformedResponseException;
import com.epam.aidial.enrichment.exception.AdasSnapshotRefusedException;
import com.epam.aidial.enrichment.exception.ErrorMessages;
import com.epam.aidial.enrichment.pull.PullDocument;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * ADAS's half of a {@code pull} pipeline: posts a document to {@code …/snapshot} or {@code …/snapshot/preview} and reads one
 * declaration.
 *
 * <p><b>The document is spliced into the request as the bytes the source sent</b>, never parsed into values and written
 * again, so no number is rounded and no member is dropped or reordered. The splice is safe because a {@link PullDocument}
 * is known to be exactly one JSON object. The body is streamed, so the document is held once.
 *
 * <p><b>The credential is chosen per call.</b> A scheduled run uses the runner's own. A dry run and an approval pass
 * their caller's, and when there is none nothing is sent: falling back to the runner's would let an anonymous caller act
 * with the runner's rights.
 *
 * <p>A refusal is raised as {@link AdasSnapshotRefusedException}, whose message is the status and code only.
 */
@Component
public class AdasSnapshotClient {

    private static final byte[] DOCUMENT_MEMBER = ",\"document\":".getBytes(StandardCharsets.UTF_8);

    private final RestClient snapshotClient;
    private final RestClient callerClient;
    private final AdasProperties properties;
    private final JsonMapper jsonMapper;

    public AdasSnapshotClient(@Qualifier(AdasClientConfiguration.ADAS_SNAPSHOT_REST_CLIENT) RestClient snapshotClient,
                              @Qualifier(AdasClientConfiguration.ADAS_CALLER_REST_CLIENT) RestClient callerClient,
                              AdasProperties properties, JsonMapper jsonMapper) {
        this.snapshotClient = snapshotClient;
        this.callerClient = callerClient;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    /** Posts a document under the runner's own credential, confirming {@code confirmDigest} when it is not null. */
    public SnapshotAnswer post(String pipelineName, long generation, PullDocument document, String confirmDigest) {
        Map<String, Object> members = members(generation);
        if (confirmDigest != null) {
            members.put("confirm_digest", confirmDigest);
        }
        InboundCredential own = StringUtils.isBlank(properties.apiKey()) ? null
                : new InboundCredential(AdasClientConfiguration.API_KEY_HEADER, properties.apiKey());
        return parse(pipelineName, send(pipelineName, "/snapshot", members, document, own));
    }

    /** Posts a document that releases the held change {@code digest}, as {@code caller}; answers ADAS's body. */
    public byte[] approve(String pipelineName, long generation, PullDocument document, String digest, InboundCredential caller) {
        Map<String, Object> members = members(generation);
        members.put("confirm_digest", digest);
        members.put("approve_held", true);
        return send(pipelineName, "/snapshot", members, document, caller);
    }

    /** Asks ADAS what a document would change, as {@code caller}; answers ADAS's body. */
    public byte[] preview(String pipelineName, long generation, PullDocument document, InboundCredential caller) {
        return send(pipelineName, "/snapshot/preview", members(generation), document, caller);
    }

    /** Reads one pipeline's compiled declaration, enabled or not, as {@code caller}. */
    public PullPipelineDto declaration(String pipelineName, InboundCredential caller) {
        byte[] body = refusing(() -> callerClient.get()
                .uri(uri -> uri.path("/v1/pipelines/{name}").queryParam("view", "compiled").build(pipelineName))
                .headers(as(caller))
                .retrieve().body(byte[].class));
        return read(body, PullPipelineDto.class, "declaration of pipeline " + pipelineName);
    }

    /** Reads what a snapshot answer decides. */
    public SnapshotAnswer parse(String pipelineName, byte[] body) {
        return read(body, SnapshotAnswer.class, "snapshot response for pipeline " + pipelineName);
    }

    private byte[] send(String pipelineName, String endpoint, Map<String, Object> members, PullDocument document,
                        InboundCredential credential) {
        // The other members are written as a complete object by the JSON library, then reopened for the document.
        byte[] object = jsonMapper.writeValueAsBytes(members);
        byte[] head = Arrays.copyOf(object, object.length - 1);
        long length = (long) head.length + DOCUMENT_MEMBER.length + document.size() + 1;
        StreamingHttpOutputMessage.Body body = out -> {
            out.write(head);
            out.write(DOCUMENT_MEMBER);
            document.writeTo(out);
            out.write('}');
        };
        return refusing(() -> snapshotClient.post()
                .uri("/v1/pipelines/{name}" + endpoint, pipelineName)
                .headers(as(credential))
                .contentType(MediaType.APPLICATION_JSON)
                .contentLength(length)
                .body(body)
                .retrieve().body(byte[].class));
    }

    private static Map<String, Object> members(long generation) {
        Map<String, Object> members = new LinkedHashMap<>();
        members.put("generation", generation);
        return members;
    }

    /** Adds the credential, or nothing when there is none. */
    private static Consumer<HttpHeaders> as(InboundCredential credential) {
        return headers -> {
            if (credential != null) {
                headers.set(credential.header(), credential.value());
            }
        };
    }

    private <T> T read(byte[] body, Class<T> type, String what) {
        T value;
        try {
            value = body == null ? null : jsonMapper.readValue(body, type);
        } catch (JacksonException e) {
            throw AdasMalformedResponseException.of(what, e);
        }
        if (value == null) {
            throw AdasMalformedResponseException.empty(what);
        }
        return value;
    }

    private byte[] refusing(Supplier<byte[]> call) {
        try {
            return call.get();
        } catch (RestClientResponseException e) {
            // Not kept as the cause: its message is the response body, and a cause is one careless log call from the log.
            String code = ErrorMessages.adasErrorCode(e).orElse(null);
            throw new AdasSnapshotRefusedException(e.getStatusCode().value(), code, code == null ? null : messageOf(e));
        }
    }

    /** The {@code message} of ADAS's error body, or null when it has none. */
    private String messageOf(RestClientResponseException e) {
        try {
            JsonNode message = jsonMapper.readTree(e.getResponseBodyAsByteArray()).get("message");
            return message != null && message.isString() ? message.asString() : null;
        } catch (JacksonException notAnErrorView) {
            return null;
        }
    }
}
