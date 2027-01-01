package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The {@code pull} pipelines synced from ADAS, by name, active and stopped alike. Kept apart from
 * {@link com.epam.aidial.enrichment.sync.PipelineCache} so that no path written for {@code enrich} pipelines — scan,
 * backfill, groups, dead letters, spend — can be handed one. The map is replaced in one swap, so a read is always of one
 * whole sync.
 */
@Component
public class PullPipelineCache {

    /** Null until the first successful read of the feed, which an empty feed is too. */
    private volatile Map<String, PullPipelineDto> pipelines;

    public PullPipelineDto get(String pipelineName) {
        return current().get(pipelineName);
    }

    public Collection<PullPipelineDto> getAll() {
        return List.copyOf(current().values());
    }

    public int size() {
        return current().size();
    }

    /** How many cached pipelines are disabled in ADAS. */
    public int stoppedCount() {
        return (int) current().values().stream().filter(pipeline -> !pipeline.enabled()).count();
    }

    /** Whether the feed has been read at least once in this process; until then a miss says nothing. */
    public boolean isPopulated() {
        return pipelines != null;
    }

    public void replaceAll(Map<String, PullPipelineDto> desired) {
        pipelines = Map.copyOf(desired);
    }

    private Map<String, PullPipelineDto> current() {
        Map<String, PullPipelineDto> snapshot = pipelines;
        return snapshot == null ? Map.of() : snapshot;
    }
}
