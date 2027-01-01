# pull-pipeline Specification

## Purpose

The runner's half of the `pull` pipeline kind: it fetches a JSON document from a configured source on the pipeline's cron
and posts it unchanged to ADAS, which validates it, compares it with the target table and writes the difference. ADAS
owns the declaration and every decision about the data; the runner owns the schedule, the source connection and the
second fetch that confirms a change.

## Requirements

### Requirement: Pull pipelines are read from their own feed

On every sync poll the runner SHALL also read `GET /v1/pipelines?kind=pull&view=compiled`, after the `enrich` feed was read
successfully. It SHALL keep `pull` pipelines apart from `enrich` ones, so that no scan, backfill, group, dead-letter or
model-call path ever handles one. A failed `pull` read SHALL leave the known `pull` pipelines and their schedules as they
were, and SHALL NOT affect `enrich` pipelines or readiness. An empty `pull` feed SHALL be applied at once. As in the `enrich` feed,
an enabled entry the runner cannot parse SHALL fail the read, and a disabled one SHALL be skipped with one WARN and read as
absent.

#### Scenario: Both kinds are synced

- **WHEN** ADAS serves one `enrich` and one `pull` pipeline, both enabled
- **THEN** each is scheduled on its own task, and the `pull` one is never scanned

#### Scenario: The pull feed fails

- **GIVEN** a scheduled `pull` pipeline
- **WHEN** a poll reads the `enrich` feed and the `pull` feed answers `500`
- **THEN** the `enrich` pipelines are reconciled, the sync counts as succeeded, and the `pull` pipeline keeps its schedule

#### Scenario: An entry that does not parse

- **GIVEN** a scheduled `pull` pipeline
- **WHEN** the `pull` feed serves another entry the runner cannot parse
- **THEN** the known pipelines keep their schedules if that entry is enabled, and are reconciled without it if it is disabled

#### Scenario: No pull pipelines

- **WHEN** the `pull` feed is empty
- **THEN** every `pull` schedule is cancelled at that poll, and the empty-feed signal of the `enrich` feed does not move

#### Scenario: A backfill of a pull pipeline

- **WHEN** a backfill is requested for the name of a `pull` pipeline
- **THEN** it is refused as for a pipeline the runner does not know

### Requirement: Admission of a pull pipeline

The runner SHALL refuse a `pull` pipeline whose trigger is not `schedule` with a cron it can parse, whose `source.connection` is
not configured, or whose `source.path` is not a relative path of `/`-separated segments of letters, digits and `._~-`,
without a `.` or `..` segment, at most 256 characters long. A refusal SHALL be logged once per generation, naming the
reason, and counted as an unsupported pipeline.

#### Scenario: A connection this runner does not have

- **WHEN** an enabled `pull` pipeline names the connection `price-list` and none of that name is configured
- **THEN** it is not scheduled, one WARN names the connection, and `runner.pipelines.unsupported` counts it

#### Scenario: A path that leaves the connection

- **WHEN** a pipeline arrives with the path `../admin`, `v1/x?all=true` or `//other-host/x`
- **THEN** it is refused, and no request is sent to the source

### Requirement: One schedule per enabled pull pipeline

Each enabled, admitted `pull` pipeline SHALL have one recurring schedule from its `trigger.cron`, a six-field cron in UTC. It
SHALL be rescheduled when the cron changes, and cancelled when the pipeline is disabled, refused or gone. A new `generation`
with the same cron SHALL NOT move the next run, which uses the declaration of the latest feed read.

#### Scenario: Disabled and enabled again

- **WHEN** a `pull` pipeline is disabled in ADAS and later enabled
- **THEN** its schedule is cancelled at the first poll that shows it disabled, and created again at the first that shows
  it enabled

#### Scenario: Another cron

- **WHEN** a pipeline returns with a new cron and a higher `generation`
- **THEN** its next run follows the new cron

#### Scenario: Another declaration on the same cron

- **GIVEN** a run that is due now, by "run now" or because it was held
- **WHEN** the pipeline returns with a higher `generation` and the same cron
- **THEN** that run keeps its time and posts under the new `generation`

### Requirement: Source connections

A connection SHALL have a name of the form `[a-z][a-z0-9_-]{0,63}`, an `http` or `https` base URL, and optionally an API key, the
header that carries it (default `Api-Key`), a connect timeout and a request timeout. A connection with a blank base URL
SHALL count as not configured. Any other malformed connection SHALL stop the startup, naming the property. The key SHALL
never default to the credential for ADAS or for model calls, and SHALL never be logged.

#### Scenario: Nothing configured

- **WHEN** the runner starts with no source settings
- **THEN** it starts normally, and every `pull` pipeline is refused for its connection

#### Scenario: A malformed base URL

- **WHEN** a connection has the base URL `core:8080/api`
- **THEN** startup fails with a message naming the connection's `base-url`

#### Scenario: Only the source's own key is sent

- **GIVEN** a connection without an API key, and a runner with `DIAL_API_KEY` and `ADAS_API_KEY` set
- **WHEN** its document is fetched
- **THEN** the request carries no credential

### Requirement: Fetching a document

The runner SHALL send one `GET` to the connection's base URL followed by `/` and the path. Only a `2xx` answer whose body is one
complete JSON object in UTF-8, received within the request timeout as a whole, SHALL count as a document. Anything else
SHALL be a failed fetch, and nothing SHALL be posted to ADAS. Redirects SHALL NOT be followed, so that the key reaches
no other address.

#### Scenario: A truncated body

- **WHEN** the source answers `200` and the body ends in the middle of a record
- **THEN** the run fails, and ADAS receives no snapshot

#### Scenario: Not one JSON object

- **WHEN** the source answers `200` with an HTML page, a JSON array, an empty body, or an object followed by more text
- **THEN** the run fails, and ADAS receives no snapshot

#### Scenario: A redirect

- **WHEN** the source answers `302` to another address
- **THEN** the run fails, and no request reaches that address

#### Scenario: A source that sends slowly

- **WHEN** the body is still arriving when the request timeout passes
- **THEN** the fetch is abandoned and the run fails

### Requirement: The document reaches ADAS unchanged

The runner SHALL post `{generation, document}` to `POST /v1/pipelines/{name}/snapshot`, with the `generation` it fetched under,
and `confirm_digest` on a second fetch. `document` SHALL be the bytes the source sent, without being parsed into values and
written again. The runner SHALL allow at least 60 seconds for the answer.

#### Scenario: A long decimal

- **WHEN** the source sends `{"budgets": [{"month": 1234567890123456.123456, "day": 200.00, "week": 1E+2}]}`
- **THEN** the `document` ADAS receives has the same bytes, with `1234567890123456.123456`, `200.00` and `1E+2` as written

#### Scenario: Repeated and unknown members

- **WHEN** the document has a repeated member and members no declaration names
- **THEN** ADAS receives all of them, in the same order

### Requirement: Documents in memory are bounded

A body over `pull.max-response-bytes` SHALL be abandoned while it is read, and the run SHALL fail naming the setting. At
most `pull.max-concurrent-documents` documents SHALL be in memory at once, over scheduled runs, dry runs and approvals
together, and each only once. A scheduled fetch that finds no room SHALL be put back for a few seconds without holding a
worker thread and without counting as a failure. A dry run or an approval SHALL be refused with `429` `pull_busy`.

#### Scenario: A document over the limit

- **WHEN** the source sends more than `pull.max-response-bytes`, with or without a `Content-Length`
- **THEN** the read stops at the limit, nothing is posted, and the failure names `pull.max-response-bytes`

#### Scenario: Three pipelines on one cron

- **GIVEN** a limit of one document
- **WHEN** three `pull` pipelines fire at the same second
- **THEN** all three run one after another, never two documents at once, and the waiting ones occupy no worker thread

#### Scenario: A dry run while a document is being handled

- **GIVEN** a limit of one document and a scheduled run in progress
- **WHEN** a dry run is requested
- **THEN** the response is `429` `pull_busy`, and the source is not called for it

#### Scenario: Room is given back

- **WHEN** a run ends in any way, a failed fetch and a timeout of ADAS included
- **THEN** another document can be fetched

### Requirement: Document content stays out of logs, errors and stored state

No log line at any level, error response, metric, trace, runtime view or stored task data SHALL contain any part of a
document. A failure SHALL be described by the connection's name, the HTTP status or the kind of problem, and a refusal of
ADAS by its status and code. A change's digest SHALL NOT be logged or shown by the runtime view, since the values
behind a small change can be guessed from it. Only the answers of a dry run and an approval, returned to the person who
asked, may carry ADAS's own content.

#### Scenario: The most verbose logging

- **GIVEN** a document holding a marker string, and logging at its most verbose level
- **WHEN** a run succeeds, a body is not valid JSON, the source answers `500` with the marker, and ADAS refuses a snapshot
- **THEN** no log record contains the marker

#### Scenario: Stored task data

- **WHEN** a second fetch is waiting
- **THEN** its stored data holds the pipeline's name, `generation`, `created_at` and the digest, and nothing else

### Requirement: A pending change is fetched a second time

On `pending` the runner SHALL store the digest with a second fetch due no earlier than `confirm_after_seconds` later. That
fetch SHALL get a new document and post it with `confirm_digest`. While it waits it SHALL hold no worker thread and SHALL
survive a restart. A pipeline SHALL have at most one second fetch, and its cron runs SHALL be skipped while it waits or
runs. After it, whatever its outcome, the next cron run SHALL start over without a digest.

#### Scenario: A confirmed change

- **WHEN** a run answers `pending` with digest `d1` and `confirm_after_seconds` 90
- **THEN** a second document is fetched at least 90 seconds later and posted with `confirm_digest` `d1`

#### Scenario: More waiting fetches than worker threads

- **GIVEN** more second fetches waiting than there are worker threads
- **WHEN** enrichment work is due
- **THEN** it runs

#### Scenario: A cron run during the wait

- **WHEN** the cron fires while a second fetch waits
- **THEN** nothing is fetched or posted for that fire, and the second fetch keeps its time

#### Scenario: A restart during the wait

- **WHEN** the runner restarts while a second fetch waits
- **THEN** the second fetch runs at its time, or as soon as the runner is back and has read the feed

#### Scenario: The second fetch shows something else

- **WHEN** the second post answers `mismatched`
- **THEN** the digest is dropped, and the next cron run posts without one

#### Scenario: The second fetch fails

- **WHEN** the source or ADAS cannot be reached for the second fetch
- **THEN** the digest is dropped, the failure is reported, and the next cron run starts over

### Requirement: A waiting fetch is dropped with its declaration

A waiting second fetch SHALL be removed at the first sync that shows its pipeline disabled, gone, refused, at another
`generation`, or recreated (another `created_at`). It SHALL check the same when it becomes due, and end without calling the
source if any of them holds.

#### Scenario: Disabled during the wait

- **WHEN** the pipeline is disabled while its second fetch waits
- **THEN** the second fetch is removed, and neither the source nor ADAS is called for it

#### Scenario: Changed during the wait

- **WHEN** the pipeline is disabled, changed and enabled again between two polls while its second fetch waits
- **THEN** the second fetch is removed, and the next cron run posts without a digest

#### Scenario: Deleted and created again at the same generation

- **WHEN** the pipeline returns with the same `generation` and another `created_at`
- **THEN** the second fetch is removed

### Requirement: What a run does with ADAS's answer

`unchanged` and `applied` SHALL complete the run. `held` SHALL be reported at WARN with its guards and counts. A
refusal or an unreachable ADAS SHALL fail the run and be reported by its status and code. `unknown_pipeline`, `pipeline_conflict`,
`pull_declaration_changed` and `pull_in_progress` SHALL end the run without a failure, since a later feed read or run
settles them. No run SHALL be repeated before the next cron run, and none SHALL be dead-lettered.

#### Scenario: A held change

- **WHEN** ADAS answers `held` with `held_by` `["max_closed_percent"]`
- **THEN** one WARN names the pipeline, the guard and the counts, and the next cron run starts over

#### Scenario: A refused snapshot

- **WHEN** ADAS answers `422` `snapshot_stale`
- **THEN** the run fails with `ADAS 422 snapshot_stale` as its error, and the next cron run fetches again

#### Scenario: Fetched under an older declaration

- **WHEN** ADAS answers `409` `pull_declaration_changed`
- **THEN** the run ends without a failure, and later runs use the declaration of the next feed read

### Requirement: No source is called while ADAS cannot take the document

While ADAS is recorded as incompatible, or before the first successful read of the `pull` feed, a due run and a due second
fetch SHALL be held without calling the source: put back for a short time, not counted as a run or a failure, and started
once the condition has passed. A run or second fetch that finds ADAS on another contract version by its own post SHALL be
held in the same way.

#### Scenario: ADAS on another contract version

- **GIVEN** ADAS recorded as incompatible, and a second fetch that becomes due
- **WHEN** ADAS becomes compatible again
- **THEN** the source was not called in between, and the second fetch then runs

#### Scenario: A daily run that came due while the runner was down

- **GIVEN** a pipeline on a daily cron whose time passed while the runner was stopped
- **WHEN** the runner starts, and the scheduler starts that run before the `pull` feed is read
- **THEN** the run is held, and starts after the first successful read instead of waiting for the next day

### Requirement: Run now

`POST /v1/pipelines/{name}/pull/run` SHALL start a run of an enabled `pull` pipeline without waiting for its cron and answer
`202`. The run SHALL be an ordinary one, under the runner's own identity, confirmation included. It SHALL be refused with
`404` `not_found` for a pipeline that is not a known `pull` one, `409` `pipeline_stopped` when it is disabled, `409`
`pull_confirmation_waiting` while a second fetch waits, `409` `pull_in_progress` while a run is executing, and `503`
`pipeline_cache_cold` before the first feed read.

#### Scenario: A run between two cron runs

- **WHEN** run now is called for an idle, enabled pipeline
- **THEN** the response is `202`, the run starts at the scheduler's next poll, and the cron continues as before

#### Scenario: Run now does not shorten the wait

- **WHEN** run now is called while a second fetch waits
- **THEN** the response is `409` `pull_confirmation_waiting` naming when it is due, and its time does not change

### Requirement: The caller's credential is used for a dry run and an approval

Every ADAS call made for a dry run or an approval SHALL carry the credential of the inbound request and SHALL NOT carry
the runner's own, not even when the request had none. The caller's credential SHALL never be sent to the source, which
is always called with the connection's key.

#### Scenario: A caller without the right

- **GIVEN** a caller who may use the runner but lacks `REGISTRY_ADMIN` in ADAS
- **WHEN** the caller requests a dry run or an approval
- **THEN** the answer is ADAS's `403` with ADAS's code, although the runner's own identity would have been allowed

#### Scenario: No inbound credential

- **GIVEN** a runner with `security.mode=none`
- **WHEN** an approval is requested without a credential
- **THEN** the calls to ADAS carry none, and an ADAS that requires one refuses them

### Requirement: Dry run

`POST /v1/pipelines/{name}/pull/try` SHALL read the declaration from ADAS, enabled or not, fetch the document, post it to
`POST /v1/pipelines/{name}/snapshot/preview`, and answer ADAS's response unchanged, digits included. It SHALL NOT write,
schedule or cancel anything.

#### Scenario: A disabled pipeline

- **WHEN** an administrator tries a complete, disabled `pull` pipeline
- **THEN** the source is called once, and the response is ADAS's outcome, digest, counts and changes

#### Scenario: A change with a long decimal

- **WHEN** ADAS answers with an `after` value of `1234567890123456.123456`
- **THEN** the response carries `1234567890123456.123456`

#### Scenario: A second fetch is waiting

- **WHEN** a pipeline is tried while its second fetch waits
- **THEN** the second fetch keeps its digest and its time

### Requirement: A dry run calls only an approved source

Before it calls the source for a dry run, the runner SHALL have ADAS confirm that the caller may do a dry run and that the
declaration would arm, the source being on ADAS's list of approved ones. Otherwise it SHALL answer ADAS's refusal and
SHALL NOT call the source. Admission's own checks SHALL apply too, refused with `422` `pipeline_not_runnable`.

#### Scenario: A source that is not approved

- **WHEN** a disabled pipeline names a path that is not in ADAS's `pull-sources`, and it is tried
- **THEN** the response is ADAS's `422` `pipeline_validation_failed`, and the source receives no request

#### Scenario: A connection this runner does not have

- **WHEN** a tried pipeline names a connection that is not configured
- **THEN** the response is `422` `pipeline_not_runnable` naming the connection

### Requirement: Approving a held change

`POST /v1/pipelines/{name}/pull/approve` with `{"digest": "…"}` SHALL fetch a new document, post it with that `confirm_digest` and
`approve_held: true`, and answer ADAS's response. A missing or blank digest SHALL be `400` `bad_request`, and a disabled
pipeline `409` `pipeline_stopped`, both without calling the source. The scheduled runs SHALL never send `approve_held`.

#### Scenario: The change is still the approved one

- **GIVEN** a held change whose digest an administrator got from a dry run
- **WHEN** the administrator approves that digest
- **THEN** the response has `outcome` `applied`

#### Scenario: The source has changed since

- **WHEN** the new document shows another change
- **THEN** the response has `outcome` `mismatched`, and nothing is written

#### Scenario: A scheduled run at the same moment

- **WHEN** ADAS answers the approval `409` `pull_in_progress`
- **THEN** the response is that status and code, and the approval can be sent again

### Requirement: Failures of a dry run and an approval

A refusal by ADAS SHALL be answered with ADAS's status, code and message. A failed fetch SHALL be `502` `pull_source_failed`,
naming the connection and the kind of failure, never the source's body. An ADAS that cannot be reached SHALL be `503`
`adas_unavailable`, and one on another contract version `503` `adas_contract_mismatch`.

#### Scenario: The source refuses the runner's key

- **WHEN** the source answers `403` to a dry run's fetch
- **THEN** the response is `502` `pull_source_failed`, naming the connection and `HTTP 403`

#### Scenario: ADAS refuses the document

- **WHEN** ADAS answers the preview `422` `snapshot_invalid` naming record 3 and a member
- **THEN** the response is `422` `snapshot_invalid` with that message

### Requirement: Pull runs are counted and logged

The runner SHALL count every run in `runner.pull.runs`, tagged by `pipeline` and `result`: ADAS's outcome, or `source_failed`,
`refused`, `adas_failed` or `skipped`. Each run SHALL leave one log line with its result and counts: at DEBUG when it is
`unchanged` or `skipped`, at WARN when it is `held` or failed, otherwise at INFO. The call to a source SHALL be logged as
the calls to ADAS are, by connection, path, status and duration. `pull` pipelines SHALL count in the cached, stopped and
unsupported gauges.

#### Scenario: A source that is down

- **WHEN** two runs in a row cannot reach the source
- **THEN** `runner.pull.runs{result="source_failed"}` rises by 2 for that pipeline, and each run logs one WARN

#### Scenario: A quiet pipeline

- **WHEN** a run is `unchanged`
- **THEN** it is counted, and nothing is logged at INFO
