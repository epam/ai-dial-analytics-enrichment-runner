# Proposal

## Why

ADAS has a new pipeline kind, `pull`, that keeps a table equal to a JSON list served by an external REST source, such as
DIAL Core's budgets. ADAS validates, compares and writes, but never calls the source: that half belongs to the runner,
and until the runner has it a `pull` pipeline does nothing.

## What Changes

- The runner reads `pull` pipelines from ADAS and runs each on its cron: it fetches the document from a configured
  connection and posts it to ADAS unchanged.
- When ADAS answers `pending`, the runner schedules a second fetch after the wait ADAS names. The wait holds no worker
  thread, and is dropped when the pipeline is disabled, changed or deleted.
- Documents are bounded: a size limit per document, and a limit on how many are in memory at once.
- New configuration: named source connections with their own URL, credential and timeouts. None is configured by default.
- New operator endpoints under `/v1/pipelines/{name}/pull/`: `run` (run now), `try` (dry run) and `approve` (write a held
  change). The last two act in ADAS under the caller's credential, never the runner's.
- The pipeline listing and the runtime view cover `pull` pipelines, and a new counter reports their runs.
- **BREAKING**: the ADAS contract version goes from 7 to 8. The runner and ADAS must be released together.

Not in this change: anything in ADAS, the budget tables and their pipelines, dashboards, and the admin UI. Pagination,
non-JSON sources and requests other than `GET` are not supported.

## Capabilities

### New Capabilities

- `pull-pipeline`: reading `pull` pipelines, source connections, fetching and posting a document, the confirming second
  fetch, bounds on documents, run now, dry run, approval, and what is reported about runs.

### Modified Capabilities

- `pipeline-sync`: the contract version becomes 8 and covers the calls for `pull` pipelines.
- `runner-ops`: the pipeline listing and the runtime view include `pull` pipelines; run now and approval are logged as
  operator actions.
- `observability`: the new per-pipeline counter joins the tagged series; the periodic status line stays with `enrich`
  pipelines.

## Impact

- Code: a new `pull` package, a second feed read in the sync, two scheduler tasks, a streaming ADAS client, one
  controller, and `AdasContract.VERSION`. The enrichment lanes do not change.
- API: three new endpoints; `kind` on the listing's entries; lane `pull` and a `pull` section in the runtime view. New error
  codes: `pull_busy`, `pull_source_failed`, `pull_in_progress`, `pull_confirmation_waiting`, `pipeline_stopped`.
- Database: no migration. The waiting fetch is a row in the scheduler's own table.
- Configuration: `PULL_MAX_RESPONSE_BYTES`, `PULL_MAX_CONCURRENT_DOCUMENTS`, `PULL_DIAL_CORE_BASE_URL`,
  `PULL_DIAL_CORE_API_KEY` and the `pull.connections` map.
- Deployment: the runner needs network access to each source. Its ADAS identity needs write access to each `pull` target.
- Docs: `docs/configuration.md`, `docs/kubernetes-exposure.md`, `docs/e2e-runbook.md`, `README.md`, the upgrade notes and the
  project context in `openspec/config.yaml` and `CLAUDE.md`.
