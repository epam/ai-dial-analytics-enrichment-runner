package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.configuration.PullProperties;
import com.epam.aidial.enrichment.dial.RoutePath;
import com.epam.aidial.enrichment.sync.PipelineRouting;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Whether this runner can run a {@code pull} pipeline at all. Asked by the sync before a pipeline is scheduled and by the
 * dry run and the approval before the source is called, so the three cannot disagree.
 *
 * <p>ADAS checks the cron and the path when the pipeline is declared. They are checked again here because the path becomes
 * part of a URL called with the connection's key, and a remote invariant is not a safe guard for that.
 */
@Component
@RequiredArgsConstructor
public class PullAdmission {

    private static final String SCHEDULE = "schedule";

    private final PullProperties properties;

    /** Why the pipeline cannot be run, or empty when it can. */
    public Optional<String> problem(PullPipelineDto pipeline) {
        if (!PullPipelineDto.KIND.equals(pipeline.kind())) {
            return Optional.of("it is not a pull pipeline");
        }
        if (pipeline.trigger() == null || !SCHEDULE.equals(pipeline.trigger().kind())) {
            return Optional.of("a pull pipeline runs on trigger kind 'schedule' only");
        }
        if (pipeline.trigger().cron() == null || !PipelineRouting.isRunnableCron(pipeline.trigger().cron())) {
            return Optional.of("trigger.cron is not a valid 6-field cron expression");
        }
        if (pipeline.source() == null) {
            return Optional.of("it declares no source");
        }
        if (properties.connection(pipeline.source().connection()).isEmpty()) {
            return Optional.of("source connection '" + pipeline.source().connection() + "' is not configured in this runner");
        }
        return RoutePath.problem(pipeline.source().path()).map(problem -> "source.path " + problem);
    }
}
