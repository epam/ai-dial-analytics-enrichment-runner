package com.epam.aidial.enrichment.adas.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * ADAS's decision about a posted document. Counts and guard names only: it carries nothing of the document, except that
 * the values behind a small change can be guessed from {@code digest}, which {@code toString()} therefore leaves out.
 *
 * @param outcome             one of {@link Outcome}, as ADAS spells it
 * @param digest              what a later post must repeat to confirm or approve this change
 * @param confirmAfterSeconds how long to wait before the second fetch; present when pending
 * @param counts              how many records were read, are open, and were added, changed, removed or deferred
 * @param heldBy              the guards that held the change
 */
public record SnapshotAnswer(
        String outcome,
        String digest,
        @JsonProperty("confirm_after_seconds") Long confirmAfterSeconds,
        Map<String, Long> counts,
        @JsonProperty("held_by") List<String> heldBy) {

    /** The decisions ADAS makes. */
    @Getter
    @RequiredArgsConstructor
    public enum Outcome {
        UNCHANGED("unchanged"), PENDING("pending"), APPLIED("applied"), MISMATCHED("mismatched"), HELD("held");

        private final String wire;
    }

    /** The decision, or null when it is not one this build knows. */
    public Outcome decision() {
        for (Outcome known : Outcome.values()) {
            if (known.getWire().equals(outcome)) {
                return known;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return "SnapshotAnswer[outcome=" + outcome + ", counts=" + counts + ", heldBy=" + heldBy + "]";
    }
}
