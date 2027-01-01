package com.epam.aidial.enrichment.web.dto.runtime;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** What ADAS last decided about a {@code pull} pipeline's document, and whether a second fetch is waiting. */
@Schema(description = "The last run ADAS answered; unknown after a restart, confirm_at excepted")
public record RuntimePullDto(
        @Schema(allowableValues = {"unchanged", "pending", "applied", "mismatched", "held"})
        @JsonProperty("last_outcome") String lastOutcome,
        @JsonProperty("last_outcome_at") Instant lastOutcomeAt,
        @Schema(description = "Records read, open, added, changed, removed and deferred")
        Map<String, Long> counts,
        @Schema(description = "The guards that held the change")
        @JsonProperty("held_by") List<String> heldBy,
        @Schema(description = "When the second fetch of a pending change is due; absent when none waits")
        @JsonProperty("confirm_at") Instant confirmAt) {
}
