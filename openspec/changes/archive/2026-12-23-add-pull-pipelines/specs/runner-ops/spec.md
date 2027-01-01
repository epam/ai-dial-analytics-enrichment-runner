# Spec Delta

## MODIFIED Requirements

### Requirement: Pipeline-cache introspection

The runner SHALL expose a read-only endpoint listing the pipelines it currently has cached, with each pipeline's
name, kind (`enrich` or `pull`), trigger kind, enabled flag, and generation. A stopped pipeline is cached, so it
SHALL be listed with `enabled: false`; a pipeline the runner refused or ADAS no longer serves is not cached and is not listed. The
entry carries **one** identifier: the name is the pipeline's identity in the ADAS registry, in this runner's
state tables and in its work-item ids alike, so there is no second id to report.

The entry SHALL report **one** declaration revision as well: the `generation` is what answers "which
declaration is this pipeline running?", and no second version number is reported beside it.

For a group pipeline the runner SHALL additionally expose its **group state** — per group: the group version, the
computed version, whether the last evaluation's input was truncated, and the evaluations charged against the
pipeline's daily ceiling — so "why has this group not been evaluated?" is answerable without database access. The
response SHALL carry identifiers, versions, timestamps and counts only, never member rows or labels.

The runner SHALL also let an operator **re-drive a single group**, re-enqueueing it through the same
deterministic identity the sweep uses, so the override cannot duplicate an item already queued for that
version. This is an explicit operator action and deliberately bypasses the readiness windows; it SHALL NOT
bypass the cost ceiling in effect, because the evaluation it triggers is charged like any other.

Because the re-drive is built at the group's *current* version, re-driving a **clean** group evaluates it at
the version already stamped. That SHALL be treated as an ordinary evaluation rather than as a losing race: its
`computed_at` and `computed_truncated` replace the previous evaluation's, and it SHALL NOT be reported as
superseded.

#### Scenario: Cached pipelines are listed

- **GIVEN** a pipeline is present in the runner's cache
- **WHEN** `GET /v1/pipelines/cache` is requested
- **THEN** the response lists that pipeline with its name, trigger kind, and generation

#### Scenario: A pull pipeline is listed with its kind

- **GIVEN** one synced `enrich` pipeline and one synced `pull` pipeline
- **WHEN** `GET /v1/pipelines/cache` is requested
- **THEN** the response lists both, with `kind` `enrich` and `pull` respectively

#### Scenario: A stopped pipeline is listed as stopped

- **GIVEN** a pipeline disabled in ADAS and cached as stopped
- **WHEN** `GET /v1/pipelines/cache` is requested
- **THEN** the response lists it with `enabled: false`

#### Scenario: A group pipeline's state is inspectable

- **GIVEN** a group pipeline with marked groups
- **WHEN** an operator requests that pipeline's group state
- **THEN** each group is reported with its version, computed version, truncation flag and evaluation count,
  and no member content

#### Scenario: An operator re-drives one group

- **GIVEN** a group that the sweep is not currently enqueueing
- **WHEN** an operator requeues that group
- **THEN** one group work item exists for its current version, and requeueing again adds none

### Requirement: Operator actions are logged with the acting principal

The runner SHALL log at INFO every operator action that changes what it does: lifting a breaker pause early,
backfill start, pause, resume and cancel, DLQ requeue, and a `pull` pipeline's run now and approval. Each line SHALL
name the action, the pipeline, the affected run or item where there is one, and the acting principal. When no principal exists (`SECURITY_MODE=none`)
the line SHALL carry `principal=-` rather than omitting the field. The line SHALL NOT carry a
request body, nor the digest of an approved change.

An operator decision and a machine decision call for opposite responses (see the paused-pipeline requirement), and
a log-only reader can distinguish them only if the decision announces who took it.

#### Scenario: An early resume names who resumed

- **GIVEN** an authenticated operator and a pipeline the breaker has paused
- **WHEN** they lift the pause through the admin endpoint
- **THEN** one INFO line names the action, the pipeline and the operator's principal

#### Scenario: An approval names who approved

- **GIVEN** an authenticated operator
- **WHEN** they approve a held change of a `pull` pipeline and ADAS answers `applied`
- **THEN** one INFO line names the action, the pipeline, the outcome and the operator's principal, without the digest

#### Scenario: An unauthenticated deployment still logs the action

- **GIVEN** `SECURITY_MODE=none`
- **WHEN** a backfill is cancelled
- **THEN** its line names the action, the pipeline and the run, with `principal=-`

### Requirement: Per-pipeline runtime view across all lanes

The runner SHALL serve `GET /v1/pipelines/{name}/runtime`, a read-only view of what one cached pipeline is doing
right now, in a single shape for the row, group, Class-1 and `pull` lanes.

The response SHALL always carry the following, for every lane, `progress` excepted for `pull`:
- `pipeline_name`, `generation`, and `lane` (`row`, `group`, `class1` or `pull`, spelled as
  the status heartbeat spells the lanes it reports);
- `status`: `state`, one of `stopped`, `active`, `paused`, `held`, `over_budget` or `backpressured`. `stopped` means
  the pipeline is disabled in ADAS. For a pause, it also carries the pause's `origin` (always `breaker`), `reason`,
  `since` and, for an expiring pause, `resumes_at`;
- `schedule`: `last_scan_at`, `next_run_at`, `running_now`, `consecutive_failures`, `last_error` and
  `last_error_at`;
- `progress`: `lag_seconds`, `has_more`, `caught_up_at` and `last_write_at`.

`schedule.last_scan_at` SHALL be the instant a live fire last committed a page or window. `next_run_at` SHALL be
omitted while `running_now` is true. `consecutive_failures` SHALL count the consecutive fires that failed. A fire
skipped by a gate completes normally and resets it to zero, so it MAY be zero while `last_error` still names the
last fire that ran. For the group lane, `progress` SHALL describe the dirty-mark scan, not evaluation.

For the row and group lanes, the response SHALL also carry:
- `queue`: work items `computing` and `awaiting_write`. These are the live work items backpressure counts, and a
  backfill run's own chunks are not among them;
- `spend_today`: successful `calls`, `tokens` and `failed_calls` for the current UTC day;
- `failures`: the live lane's `total` and `requeueable_total`, equal to what the DLQ listing reports for this
  pipeline and lane `live`. The dead letters themselves are read from that listing, not from this view.

For the group lane only, the response SHALL also carry `groups`: `pending`, `ready`, `waiting_idle` and
`ceiling_blocked`.

For the `pull` lane, the response SHALL carry `pull` instead of `progress`: `last_outcome`, `last_outcome_at`, `counts` and,
for a held run, `held_by`, all of the last run ADAS answered, and `confirm_at` while a second fetch waits. `confirm_at` SHALL
come from durable state and the others from process memory, so a restart omits them until the next run. `schedule` SHALL
carry no `last_scan_at`, and its `last_error` SHALL cover second fetches too. A `pull` pipeline's `state` is only ever `stopped`,
`held` or `active`; `held` there means an incompatible ADAS, as for every lane, and not a change held by a guard.

A section that does not apply to the pipeline's lane SHALL be omitted rather than filled with zeros. A field that
applies but that the runner does not currently know SHALL be omitted rather than estimated, as the runner omits
every null property. Since the section's presence already says it applies, a field missing from a present section
means unknown, unless this requirement gives the absence a meaning: not paused, a pause that does not expire, no
error, or running now.

The status SHALL be derived by the same logic as the status heartbeat, so the two never disagree about one pipeline
at one instant:
- Precedence is stopped, then paused, then held, then over_budget, then backpressured, then active. Stopped comes
  first because it is the one state a user chose: a stopped pipeline that the breaker also paused runs nothing
  whatever the breaker decides, and the pause is still listed by the paused-pipeline listing.
- A Class-1 or `pull` pipeline is never over_budget or backpressured.

The view SHALL NOT report the heartbeat's stall flag. Stalled is a heuristic, and the view reports state, not a
health verdict.

`queue` SHALL be reported alongside lag for the row and group lanes. The scan advances the cursor when work is
enqueued, not when it is written, so a lag of zero does not mean that the pipeline's rows are written.

For a group pipeline, `pending` SHALL count the dirty groups. `ready` and `ceiling_blocked` SHALL be counted with the
same readiness predicate the sweep selects with. `ready` SHALL count the pending groups that are ready and within
the cost ceiling, and `ceiling_blocked` those that are ready but over it. `waiting_idle` SHALL count the pending
groups that are not yet ready. So `pending` SHALL equal `ready + ceiling_blocked + waiting_idle`. A group whose
work is already queued is still counted as ready. A poison group that dead-lettered is stamped computed, so it is not
counted as pending. It SHALL be counted only under `failures`. A group archived after exhausting its retries stays
pending and is counted under both.

A declaration the runner cannot parse, such as a malformed readiness window, SHALL omit only the sections that
depend on it, and SHALL NOT fail the read. Such a declaration already fails the pipeline's own fires and sweeps,
and the view is what an operator opens to find out why.

A cache that has never synced SHALL be answered with the existing 503 `pipeline_cache_cold`, before any lookup. A
name in no cache SHALL be answered with the same 503 while the `pull` feed has not been read in this process, because it
may be a `pull` pipeline, and with 404 `not_found` once both feeds have been read. A stopped pipeline is cached, so
it SHALL be answered with 200 and its full view, its persisted progress and queue included: a stop keeps that
state, and the view is where an operator checks what a restart will continue from.

#### Scenario: A row pipeline reports its queue next to its lag

- **GIVEN** a row pipeline whose scan has caught up while chunks are still queued for the model
- **WHEN** its runtime view is read
- **THEN** `progress.lag_seconds` is 0, `progress.has_more` is false and `queue.computing` is above zero
- **AND** `groups` is absent

#### Scenario: A group pipeline reports readiness counts

- **GIVEN** a group pipeline declaring a daily cost ceiling, with three dirty groups: one ready, one still inside
  its idle window, and one ready but at its daily cost ceiling
- **WHEN** its runtime view is read
- **THEN** `groups.pending` is 3, `groups.ready` is 1, `groups.waiting_idle` is 1 and `groups.ceiling_blocked` is 1

#### Scenario: A Class-1 pipeline reports its failure without a DLQ

- **GIVEN** a Class-1 pipeline whose last two materialize fires failed
- **WHEN** its runtime view is read
- **THEN** `schedule.consecutive_failures` is 2 and `schedule.last_error` names the failure
- **AND** `queue`, `spend_today`, `failures` and `groups` are absent

#### Scenario: A pull pipeline reports its waiting second fetch

- **GIVEN** a `pull` pipeline whose last run was `pending`
- **WHEN** its runtime view is read
- **THEN** `pull.last_outcome` is `pending`, `pull.confirm_at` is when the second fetch is due, and no digest is shown
- **AND** `progress`, `queue`, `spend_today`, `failures` and `groups` are absent

#### Scenario: A held change is reported with its guard

- **GIVEN** a `pull` pipeline whose last run was held by `max_closed_percent`
- **WHEN** its runtime view is read
- **THEN** `status.state` is `active`, `pull.last_outcome` is `held` and `pull.held_by` names the guard

#### Scenario: A successful fire clears the last error

- **GIVEN** a pipeline whose previous fire failed
- **WHEN** its next fire completes and its runtime view is read
- **THEN** `schedule.last_error` is absent and `schedule.consecutive_failures` is 0

#### Scenario: Status agrees with the heartbeat

- **GIVEN** a row pipeline over its daily spend budget
- **WHEN** its runtime view is read and the status heartbeat runs
- **THEN** the view's `status.state` is `over_budget` and the heartbeat line reads `over budget`

#### Scenario: A stalled pipeline is not flagged in the view

- **GIVEN** a row pipeline that the status heartbeat reports as stalled
- **WHEN** its runtime view is read
- **THEN** `status` carries its `state` and no `stalled` property

#### Scenario: A pause is reported with its origin

- **GIVEN** a pipeline auto-paused by the circuit breaker, with breaker pauses set to expire
- **WHEN** its runtime view is read
- **THEN** `status.state` is `paused`, `status.origin` is `breaker` and `status.resumes_at` is set

#### Scenario: A stopped pipeline reports its state rather than not-found

- **GIVEN** a row pipeline disabled in ADAS and cached as stopped, with chunks held in its queue
- **WHEN** its runtime view is read
- **THEN** the response is 200, `status.state` is `stopped`, and `queue` counts the held chunks

#### Scenario: Failure totals match the DLQ listing

- **GIVEN** a row pipeline with live dead letters, some of them requeueable
- **WHEN** its runtime view is read
- **THEN** `failures.total` and `failures.requeueable_total` equal the `total` and `requeueable_total` that
  `GET /v1/dlq` reports for that pipeline and lane `live`

#### Scenario: An unparseable readiness window omits only the group counts

- **GIVEN** a group pipeline whose `ready_when.idle` cannot be parsed
- **WHEN** its runtime view is read
- **THEN** the response is 200, `groups` is absent, and `status`, `schedule` and `queue` are present

#### Scenario: An uncached pipeline is not found

- **WHEN** the runtime view of a pipeline absent from both synced caches is read
- **THEN** the response is 404 with error code `not_found`

#### Scenario: A cold cache is not reported as a missing pipeline

- **GIVEN** a runner that has not completed its first pipeline sync
- **WHEN** the runtime view of any pipeline is read
- **THEN** the response is 503 with error code `pipeline_cache_cold`
