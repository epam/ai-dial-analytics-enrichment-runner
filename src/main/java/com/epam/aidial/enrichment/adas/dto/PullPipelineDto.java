package com.epam.aidial.enrichment.adas.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * A {@code pull} pipeline as the runner reads it from ADAS's compiled view: when to fetch, from where, and which
 * declaration that is. Everything else on the entry — the record mapping, the key, the guards — is ADAS's to apply and is
 * deliberately not modelled, so the runner cannot come to depend on what a document holds.
 *
 * @param generation the declaration revision a snapshot is posted under
 * @param createdAt  when the name was registered; another value under one name is another pipeline
 */
public record PullPipelineDto(
        String name,
        String kind,
        boolean enabled,
        long generation,
        @JsonProperty("created_at") Instant createdAt,
        Trigger trigger,
        Source source) {

    /** The registry kind this models. */
    public static final String KIND = "pull";

    /** The trigger. {@code kind} is text, so a kind the runner does not know is refused by name rather than failing the feed. */
    public record Trigger(String kind, String cron) {
    }

    /** Where the document is: the name of a runner-side connection, and a path relative to its base URL. */
    public record Source(String connection, String path) {
    }
}
