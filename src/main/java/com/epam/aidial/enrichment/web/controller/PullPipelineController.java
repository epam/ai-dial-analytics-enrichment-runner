package com.epam.aidial.enrichment.web.controller;

import com.epam.aidial.enrichment.adas.InboundCredential;
import com.epam.aidial.enrichment.pull.PullOperatorService;
import com.epam.aidial.enrichment.web.dto.admin.PullApprovalRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator actions on a {@code pull} pipeline. The dry run and the approval answer ADAS's body byte for byte, because it
 * carries decimals that reading and writing again could round.
 */
@RestController
@RequestMapping("/v1/pipelines/{name}/pull")
@RequiredArgsConstructor
@Tag(name = "Pull pipelines", description = "Run a pull pipeline now, dry-run it, or approve a held change")
public class PullPipelineController {

    private final PullOperatorService operatorService;

    @PostMapping("/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Run a pull pipeline now",
            description = "Starts an ordinary run at the scheduler's next poll, under the runner's own identity; a change still "
                    + "needs its confirming second fetch. 404 for a name that is not a known pull pipeline, 409 "
                    + "`pipeline_stopped`, `pull_confirmation_waiting` or `pull_in_progress`, 503 `pipeline_cache_cold`.")
    public void run(@PathVariable("name") String pipelineName) {
        operatorService.runNow(pipelineName);
    }

    @PostMapping(value = "/try", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Dry-run a pull pipeline",
            description = "Fetches the document and answers ADAS's preview: the outcome, digest, counts and up to 100 changes. "
                    + "Writes nothing, and works on a disabled pipeline. ADAS is called with the caller's credential, and its "
                    + "refusals are answered with its status and code. 422 `pipeline_not_runnable`, 429 `pull_busy`, 502 "
                    + "`pull_source_failed`, 503 `adas_unavailable` or `adas_contract_mismatch`.")
    public ResponseEntity<byte[]> dryRun(@PathVariable("name") String pipelineName,
                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                         @RequestHeader(value = InboundCredential.API_KEY_HEADER, required = false) String apiKey) {
        return json(operatorService.dryRun(pipelineName, InboundCredential.of(authorization, apiKey)));
    }

    @PostMapping(value = "/approve", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Approve a held change",
            description = "Fetches the document again and writes the change if it still has the given digest, taken from a dry run; "
                    + "otherwise the outcome is `mismatched` and nothing is written. ADAS is called with the caller's credential, "
                    + "which needs REGISTRY_ADMIN there. 409 `pipeline_stopped`; otherwise as the dry run.")
    public ResponseEntity<byte[]> approve(@PathVariable("name") String pipelineName, @Valid @RequestBody PullApprovalRequest request,
                                          @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                          @RequestHeader(value = InboundCredential.API_KEY_HEADER, required = false) String apiKey) {
        return json(operatorService.approve(pipelineName, request.digest(), InboundCredential.of(authorization, apiKey)));
    }

    private static ResponseEntity<byte[]> json(byte[] body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
