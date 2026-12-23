# Spec Delta

## MODIFIED Requirements

### Requirement: Every ADAS call declares a contract version and every response is checked for its echo

The runner SHALL send an `Adas-Contract-Version` request header, naming the contract version this build
was written against, on **every** call to ADAS — the sync feeds, all four enrichment data-plane endpoints, the dry run's
trial-input read, and the declaration read, snapshot and snapshot preview of a `pull` pipeline — and SHALL verify that each ADAS response carries the same value in a header of the same name. A response whose
echo is **absent** SHALL be treated as coming from an ADAS older than the contract; a response whose echo
**differs** SHALL be treated as coming from an ADAS on the other side of a version bump. Both SHALL be
classified as *incompatible* and SHALL NOT be interpreted further.

The version SHALL be a constant of the build, compared for equality, and SHALL NOT be configurable — the
same rule and the same reason as the hard-coded `view=compiled`: the only wrong setting disables every
pipeline at once and does so silently.

**Contract 2** reshaped the compiled projection: the transform is carried on the declaration, its
variable map at `transform.inputs` rather than a top-level `vars`, and a derived top-level `response_schema`
is served. Because the echo is verified before a response body is interpreted, a runner on an earlier
contract meeting that feed classifies it incompatible and never reads it: the expensive failure a shape
mismatch could otherwise cause — binding no variables, rendering literal `{{placeholder}}` text, being
charged for the call and storing the answer as a label — is unreachable without any new mechanism.

**Retiring `on_ingest` and `advanced.scan_every` raises it to 3**, again on both sides in the same window.
Under contract 3 every row-grain entry arrives as `schedule` with a `trigger.cron`, and no entry carries
`scan_every`. The runner reads that feed with one clock per lane and no lane default to fall back to, so a
runner on 3 and an ADAS on 2 are refused by the same echo check, and nothing else is added for the bump.

**Aligning row-grain enrichments with their source's partitions raises it to 4**, on both sides in the same
window. For a row-trigger pipeline whose target is aligned, ADAS's scan returns a `__partition_v` member in
every row and its write-back requires that member back on every row (see the `enrichment-worker` capability).
A runner on 3 would drop the member and have every such write-back refused row by row after its model call
was paid for; the bump turns that into one refusal of the whole build by the same echo check, and nothing
else is added for it.

**Adding the `dial_app_route` transform preset raises it to 5**, on both sides in the same window. Under
contract 5 an entry's `transform.preset` may be `dial_app_route` and its `transform` may carry `route`. A
runner on 4 cannot decode the preset. Without the bump it would fail on those entries one at a time, or,
reading an unknown preset as the default, call a route application's chat-completions endpoint. The echo
check refuses the build as a whole instead, and nothing else is added for it.

**Adding the per-pipeline `advanced.input_token_budget` raises it to 6**, on both sides in the same window.
Under contract 6 an entry's `advanced` may carry `input_token_budget`. A runner on 5 would ignore the member and
keep trimming a pipeline whose operator switched trimming off, or set a ceiling of its own, with nothing to say
so. The echo check refuses that build as a whole instead, and nothing else is added for it.

**Adding the dry run's `trial-input` read raises it to 7**, on both sides in the same window. Under contract 7
ADAS serves `POST /v1/pipelines/{name}/trial-input` (see the `pipeline-dry-run` capability). A runner on 7
talking to an ADAS on 6 would meet an unmapped-path `404` it could not tell from an unknown pipeline without
reading codes, and an ADAS on 7 refuses a runner on 6 on every data-plane call. The echo check refuses the
pair as a whole instead, and nothing else is added for it.

**Adding the `pull` kind raises it to 8**, on both sides in the same window. Under contract 8 ADAS serves the feed
`GET /v1/pipelines?kind=pull&view=compiled` and the endpoints `POST /v1/pipelines/{name}/snapshot` and
`/snapshot/preview` (see the `pull-pipeline` capability). A runner on 7 would never run a `pull` pipeline, with nothing to
say so, and an ADAS on 7 lacks the endpoints. The echo check refuses the pair as a whole instead, and nothing else is
added for it.

**No `contract` query parameter SHALL be added to the feed request, and no `contract` member SHALL be
read from a response body.** Both would duplicate this header. The header already covers every call named above, and it covers responses a body
member cannot reach — a `401`, a `403`, an unmapped-path `404` — which is the distinction that makes an absent
echo mean "older than the contract" rather than "malformed". Two integers with one bump condition would
be two spellings of one fact.

The header SHALL be applied and verified by **one** component that every HTTP client for ADAS is built with, rather
than in each ADAS client class, so a client that is added later cannot omit it. That same component SHALL **record** the
verdict, because it is the only component that observes every response: a skew beginning between polls is
met first by whichever call comes first — usually a scan tick or a write-back, not the feed — and a
verdict recorded only by the poll would leave the paid-work gate (see the `enrichment-worker` capability)
reading a stale *compatible* for up to a poll interval.

ADAS carries the echo on responses under its `/v1/pipelines` prefix, where all of this runner's call
sites lie. A call site added outside that prefix SHALL be treated as a change to both halves of the
contract, since it would receive no echo and be classified as skewed.

Verification is what makes the skew detectable at all: an unknown *request* header is silently ignored by
any Spring service, so nothing the runner sends can prove the far side understood it. An unknown *response*
header is the one signal an older ADAS cannot forge, so its absence is a fact rather than an inference.

**The verdict SHALL be taken only on a response ADAS produced.** Two kinds of outcome carry no echo
without meaning skew, and neither SHALL produce a verdict or change the recorded compatibility state:

- **A transport failure.** The response status SHALL be read before any header. On a request with a body,
  the HTTP client does not read the status line itself. After a read timeout or a reset, header access
  then returns an empty set instead of failing, which looks exactly like an absent echo — so a timed-out
  write-back would otherwise hold every paid work item as contract skew. Reading the status first
  surfaces the failure as the transport failure it is. It SHALL reach callers as a `RestClientException`
  subtype (`AdasTransportException`, a `ResourceAccessException`), so the existing transient
  classification and its stage are preserved. Its message SHALL name the call, the pipeline where known,
  the elapsed time and the `adas.read-timeout-ms` it ran against — never a response body.
- **A gateway error.** A `502`, `503` or `504`, or any other `5xx` without the echo, comes from the ingress
  or a proxy in front of ADAS, because ADAS sets the echo on every response it produces under the prefix,
  error responses included. It SHALL be surfaced as a server error to the caller.

#### Scenario: A response without the echo is incompatible

- **GIVEN** an ADAS that answers 200 with a well-formed envelope but no `Adas-Contract-Version` header
- **WHEN** the sync poll runs
- **THEN** the response is classified incompatible and its body is not interpreted

#### Scenario: A response echoing a different version is incompatible

- **GIVEN** an ADAS that echoes a contract version other than this build's
- **WHEN** any ADAS call is made
- **THEN** the call fails as incompatible, naming both versions

#### Scenario: A matching pair behaves exactly as before

- **GIVEN** an ADAS echoing this build's contract version
- **WHEN** the sync poll and the data-plane calls run
- **THEN** every behaviour specified elsewhere in this capability is unchanged

#### Scenario: A read timeout on a write is a transport failure, not skew

- **GIVEN** a compatible ADAS that delays its response to a data-plane POST past `adas.read-timeout-ms`
- **WHEN** the call times out
- **THEN** it fails with `AdasTransportException` naming the call, the elapsed time and the timeout
- **AND** no contract-mismatch error is raised and the compatibility state stays compatible
- **AND** a row chunk that hits it retries as a transient failure in its own stage

#### Scenario: A gateway error leaves the verdict untouched

- **GIVEN** a compatible runner
- **WHEN** an ADAS call returns 502 with no `Adas-Contract-Version` header
- **THEN** the call fails as a server error and the compatibility state stays compatible

#### Scenario: A runner on 5 refuses an ADAS on 4

- **GIVEN** an ADAS echoing contract `4`
- **WHEN** a runner built on contract `5` polls the feed
- **THEN** the response is classified incompatible and no pipeline is admitted from it

#### Scenario: The runner declares contract 7

- **GIVEN** a runner built on contract `7`, and an ADAS echoing `8`
- **WHEN** the runner polls the feed
- **THEN** the response is classified incompatible and no pipeline is admitted from it

#### Scenario: The runner declares contract 8

- **WHEN** the runner makes any call to ADAS, a snapshot under the caller's credential included
- **THEN** the call carries `Adas-Contract-Version: 8`, and a response echoing `7` is classified incompatible
