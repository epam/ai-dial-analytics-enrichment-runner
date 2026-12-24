package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * What a waiting second fetch stores: which declaration the pending change was seen under, and its digest. A mutable POJO
 * so db-scheduler's serializer can round-trip it. It never holds any part of the document, and {@code toString()} leaves
 * the digest out, because the values behind a small change can be guessed from it.
 *
 * <p>{@code createdAt} is ADAS's {@code created_at} as text: with {@code generation} it tells a pipeline from another one
 * created later under the same name.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PullConfirmation {

    private String pipelineName;
    private long generation;
    private String createdAt;
    @ToString.Exclude
    private String digest;

    public static PullConfirmation of(PullPipelineDto pipeline, String digest) {
        return new PullConfirmation(pipeline.name(), pipeline.generation(), String.valueOf(pipeline.createdAt()), digest);
    }

    /** Whether {@code pipeline} is still the enabled declaration the change was seen under. */
    public boolean isFor(PullPipelineDto pipeline) {
        return pipeline != null && pipeline.enabled() && pipeline.generation() == generation
                && String.valueOf(pipeline.createdAt()).equals(createdAt);
    }
}
