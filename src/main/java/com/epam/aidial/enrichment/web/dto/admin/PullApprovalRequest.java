package com.epam.aidial.enrichment.web.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/** Which held change to approve. */
public record PullApprovalRequest(
        @NotBlank
        @Schema(description = "The digest of the change, as the dry run answered it")
        String digest) {

    /** Leaves the digest out: the values behind a small change can be guessed from it. */
    @Override
    public String toString() {
        return "PullApprovalRequest[digest=***]";
    }
}
