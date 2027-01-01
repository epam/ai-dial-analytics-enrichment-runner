package com.epam.aidial.enrichment.web.mapper;

import com.epam.aidial.enrichment.adas.dto.PipelineDto;
import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.web.dto.admin.PipelineCacheEntryDto;
import com.epam.aidial.enrichment.web.dto.admin.PipelineCacheResponse;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.util.Collection;
import java.util.stream.Stream;

/** Maps cached pipelines to the ops introspection DTOs. */
@Mapper(componentModel = "spring")
public interface PipelineCacheMapper {

    @Mapping(target = "kind", constant = "enrich")
    @Mapping(target = "triggerKind", source = "trigger.kind")
    PipelineCacheEntryDto toEntry(PipelineDto pipeline);

    /** Admission lets a {@code pull} pipeline into its cache on the {@code schedule} trigger only. */
    @Mapping(target = "triggerKind", constant = "SCHEDULE")
    PipelineCacheEntryDto toEntry(PullPipelineDto pipeline);

    default PipelineCacheResponse toResponse(Collection<PipelineDto> pipelines, Collection<PullPipelineDto> pullPipelines) {
        return new PipelineCacheResponse(Stream.concat(pipelines.stream().map(this::toEntry),
                pullPipelines.stream().map(this::toEntry)).toList());
    }
}
