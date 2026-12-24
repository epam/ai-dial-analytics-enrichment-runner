# Tasks

## 1. Configuration and connections

- [x] 1.1 Add `PullProperties` (`pull.max-response-bytes` 60MB, `pull.max-concurrent-documents` 1, `pull.connections.<name>` with
  `base-url`, `api-key`, `api-key-header`, `connect-timeout` 5s, `request-timeout` 30s), validated at startup and with the key
  redacted. Verify with binding tests: nothing configured, a blank `dial-core`, a bad name, a malformed base URL, a limit
  below 1, and no key in `toString()`
- [x] 1.2 Add the settings to `application.yml`, with `dial-core` declared in advance, and a "Pull pipelines" section to
  `docs/configuration.md`: the settings, an external file with a second connection, the limits against ADAS's and the heap, how
  often a cron should fire, and network access. Verify that every new property has a row there

## 2. Reading and scheduling pull pipelines

- [x] 2.1 Add `PullPipeline`, `PullPipelineCache` and the `kind=pull` read to `AdasRegistryClient`. Verify with WireMock: both query
  parameters, the envelope, an unparseable entry, and an entry with members the runner does not know
- [x] 2.2 Add admission: trigger, cron, connection and path, sharing the grammar with `RoutePath`. Verify each refusal with a unit
  test, and that it is logged once per generation
- [x] 2.3 Add the `pull-run` and `pull-confirm` tasks and `PullPipelineSync`: create, reschedule and cancel `pull-run`, and remove
  `pull-confirm` rows that no longer match. Verify with an integration test: enable, disable, new cron, new `generation` (which
  keeps the time of the next run), new
  `created_at`, deletion, an empty feed, and a failing `pull` feed that leaves `enrich` pipelines and readiness alone

## 3. Fetching and posting a document

- [x] 3.1 Add the source client: JDK `HttpClient`, HTTP/1.1, no redirects, a timeout over the whole answer, the byte limit, the
  check for one complete UTF-8 JSON object, and its call-timing line. Verify with WireMock: truncated, HTML, array, empty,
  trailing text, UTF-16, over the limit with and without `Content-Length`, a redirect, a slow body, `403`, and no credential of
  ADAS or DIAL
- [x] 3.2 Move the contract check into one component, used by the interceptor and by a request-factory wrapper that does not
  buffer. Verify that the existing contract tests pass unchanged and that the wrapper passes the same cases
- [x] 3.3 Add the snapshot client, streaming the envelope with a known length, with the credential given per call. Verify that
  the posted `document` is byte for byte what the source sent, for long decimals, exponents, repeated members and non-ASCII
  text, and that `401` and `413` arrive as such
- [x] 3.4 Add the document permit. Verify with a test under a heap limit that a document near 60MB is fetched and posted without
  a second copy, and that the permit is released after each kind of failure

## 4. Runs and the second fetch

- [x] 4.1 Add the run: held while ADAS is incompatible or the feed unread, permit, fetch, post, and what follows each outcome and refusal, as the spec lists them.
  Verify one test per outcome and per refusal code, and that a scheduled run never sends `approve_held`
- [x] 4.2 Add the second fetch: scheduling on `pending`, skipped cron fires, the check of `generation` and `created_at`, removal after
  a failure, and holding while ADAS is incompatible or the feed unread. Verify with an integration test against PostgreSQL:
  confirmed, mismatched, failed, disabled and changed during the wait, a restart, and more waiting fetches than threads while
  other work runs
- [x] 4.3 Put a run without a permit back after 5 seconds without a failure. Verify that three pipelines on one cron run one after
  another with `consecutive_failures` 0
- [x] 4.4 Add `runner.pull.runs`, the span, the log lines and the MDC identity for both tasks, and count `pull` pipelines in the
  cached, stopped and unsupported gauges. Verify against the metrics endpoint and with captured log events
- [x] 4.5 Add a test with a marker string in the document and logging at its most verbose level, over success and every failure
  path. Verify that the marker is in no log record, metric, error, runtime view or `scheduled_tasks` row, and the digest in no
  log record and no runtime view

## 5. Operator endpoints

- [x] 5.1 Add `POST /v1/pipelines/{name}/pull/run`. Verify `202`, each refusal, that a waiting fetch keeps its time, and the operator
  action line
- [x] 5.2 Add `POST /v1/pipelines/{name}/pull/try`: the declaration as the caller, admission's checks, the check with an empty document,
  the fetch, and the preview passed on as bytes. Verify that the source is not called for a refused caller or an unapproved
  path, that every ADAS call carries only the caller's credential, that none is sent when the request had none, and that digits
  survive
- [x] 5.3 Add `POST /v1/pipelines/{name}/pull/approve`. Verify `applied`, `mismatched`, a missing digest, a disabled pipeline, ADAS's
  `403` and `409`, the credential, and the operator action line without the digest
- [x] 5.4 Add the new error codes to `DefaultExceptionHandler` and the endpoints to the OpenAPI description. Verify the `ErrorView`
  of each code
- [x] 5.5 Add `kind` to the pipeline listing, and the `pull` lane to the runtime view. Verify pending, held, failed, stopped and
  after a restart
- [x] 5.6 Add the endpoints to `docs/kubernetes-exposure.md`, and how to run, try and approve to `docs/configuration.md` with a link to
  the ADAS guide. Verify the documented requests against a running instance

## 6. Contract version and release documentation

- [x] 6.1 Raise `AdasContract.VERSION` to 8 and describe the step in its Javadoc. Verify that a response echoing 7 is incompatible
- [x] 6.2 Update `openspec/config.yaml`, `CLAUDE.md` and `README.md` for the fourth lane and contract 8, and write the upgrade notes of the
  release that carries this change: the paired deployment, the first connection and the rollback. Verify the public-repo
  hygiene search from `CLAUDE.md` finds nothing in the changed files

## 7. Integration check

- [x] 7.1 Add a `pull` section to `docs/e2e-runbook.md` and run it against a local ADAS built from the matching change: dry run of a
  disabled pipeline, an unapproved path that the source never sees, first run, confirmation, an unchanged run, a held change
  and its approval. Verify each outcome in `pull_runs`
- [x] 7.2 Run `./gradlew clean build` and `perl scripts/openspec-validate.pl add-pull-pipelines`. Verify that both pass
