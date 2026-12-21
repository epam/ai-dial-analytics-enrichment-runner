# Tasks

## 1. Parse source-row responses as they stream in

- [x] 1.1 Change `AdasScanClient.scan` to use `exchange(...)` and parse `ScanResponse` with
  `jsonMapper.readValue(InputStream, …)`, keeping the empty-body and HTTP-error classification it has today.
  Verify that the existing `ScanIntegrationTest` and `AdasContractIntegrationTest` pass unchanged.
- [x] 1.2 Apply the same change to `AdasGroupFetchClient` and `AdasTrialInputClient`. Verify that
  `GroupWorkerIntegrationTest`, `DryRunIntegrationTest` and `DryRunParityIntegrationTest` pass unchanged.
- [x] 1.3 Add a WireMock test that serves a malformed scan body. Verify that the read fails, the cursor does not
  move, and no part of the body appears in the captured log ("A malformed page fails the read as before").

## 2. Bound a scan page by bytes, with an adaptive limit and a row ceiling

- [x] 2.1 Add `scan.max-page-bytes` (`SCAN_MAX_PAGE_BYTES`, default `16MB`) and `scan.max-row-bytes`
  (`SCAN_MAX_ROW_BYTES`, default `64MB`) to `ScanProperties` and `application.yml`, as `DataSize`. Reject a
  non-positive value, and a row ceiling below the page budget. Extend `ScanPropertiesTest` to cover binding and
  both rejections.
- [x] 2.2 Add `ByteBudgetInputStream` and `PageTooLargeException`, and give `AdasScanClient` a bounded read.
  Unit-test the stream at, below and above the budget. Verify with WireMock that an oversize body throws
  `PageTooLargeException` before the whole body has been read, and that the client stays usable afterwards.
- [x] 2.3 Add `ScanPageLimits` (per pipeline: learned limit and generation; halve on oversize; double after a full
  page at ≤ ¼ budget, capped at the resolved limit; forget on a generation change). Unit-test each scenario of
  "A pipeline's page limit adapts to the size of its rows".
- [x] 2.4 Add `ScanPageReader` and make `PipelineScanExecutor.drain` read through it. On `PageTooLargeException`
  it halves the limit and retries the same cursor without spending `max-pages-per-fire`. A page of one row is read
  up to `scan.max-row-bytes`, and past it the read fails with `ScanRowTooLargeException`, which is in
  `ErrorMessages`' curated list. Extend `PipelineScanExecutorTest` with every scenario of "A scan page is bounded by
  bytes as well as rows", including "A row past the row ceiling stalls the scan without ending the process".
- [x] 2.5 Make `BackfillExecutor.scanPage` read through the same reader. Verify in `BackfillIntegrationTest` that a
  backfill page over the budget is retried at half the limit, and that a backfill starts from the live scan's
  learned limit.
- [x] 2.6 Make `PipelineSyncService` forget the learned limit of a pipeline that leaves the feed.

## 3. Bound a work item by bytes

- [x] 3.1 Add `scan.max-chunk-bytes` (`SCAN_MAX_CHUNK_BYTES`, `DataSize`, default `4MB`) to `ScanProperties` and
  `application.yml`. Extend `ScanPropertiesTest` to cover it.
- [x] 3.2 Make `ChunkBuilder` measure each row's serialized `inputs` with a discarding counting stream, and close a
  chunk before a row that would pass the budget, with at least one row per chunk. Extend `ChunkBuilderTest` with
  every scenario of "A work item is bounded by bytes as well as rows", including the 40%-of-budget case and the
  oversize single row.
- [x] 3.3 Verify in `BackfillIntegrationTest` that backfill pages chunk under the same budget.

## 4. Bound the dry run's sample

- [x] 4.1 Give `AdasTrialInputClient.fetch` a byte budget, and make `DryRunService` pass `scan.max-row-bytes` and
  map an abandoned read to `DryRunInputTooLargeException`. Map it in `DefaultExceptionHandler` to `422
  trial_input_too_large`, and name it in the dry-run endpoint's OpenAPI description.
- [x] 4.2 Verify in `DryRunIntegrationTest` that a sample past the ceiling is answered `422
  trial_input_too_large`, with no DIAL call and nothing charged.

## 5. Report the new signals

- [x] 5.1 Add to `RunnerMetrics`:
  - `runner.scan.pages.oversize` (tags `pipeline`, `lane`);
  - the per-pipeline page-limit gauge `runner.scan.page.limit`;
  - `runner.executions.dead` (tag `task`), incremented by `ExecutionMdcListener.onExecutionDead`.

  Verify that each name is what `/actuator/prometheus` exposes, in `OpsSignalsIntegrationTest`, and that the
  listener counts a dead execution, in `ExecutionMdcListenerTest`.

## 6. Size the heap in the image

- [x] 6.1 Make `docker-entrypoint.sh` add `-XX:MaxRAMPercentage=75.0` and `-XX:+ExitOnOutOfMemoryError`, each only
  when none of `JAVA_OPTS`, `JAVA_TOOL_OPTIONS` or `JDK_JAVA_OPTIONS` already sets it. Verify with a shell test
  that runs the script's option logic for the unset, `-Xmx`, `MaxRAMPercentage` and exit-flag-only cases.

## 7. Documentation and integration

- [x] 7.1 Document `SCAN_MAX_PAGE_BYTES`, `SCAN_MAX_ROW_BYTES` and `SCAN_MAX_CHUNK_BYTES` as rows of the Scan table
  in `docs/configuration.md`, each stating its behavior in the row. Document the heap defaults as a table and the
  memory-limit requirement under "Container environment", and `runner.executions.dead` in the job scheduler's
  heartbeat row.
- [x] 7.2 Create `docs/release-0.25-upgrade.md` in the layout of `docs/release-0.24-upgrade.md`, covering the heap
  default and memory-limit requirement, the three byte settings and their behavior, the new metrics and how to read
  them, and `422 trial_input_too_large`. Verify that every configuration key it names exists in
  `docs/configuration.md`.
- [x] 7.3 Run the public-repo hygiene sweep from `CLAUDE.md` over the change's files, and verify that it finds
  nothing.
- [x] 7.4 Run `perl scripts/openspec-validate.pl bound-heap-against-heavy-rows` and verify that it exits 0.
- [x] 7.5 Run `./gradlew clean build` and verify that it passes.

## Workflow follow-up

- Archive the change after review, which merges the delta specs into `openspec/specs/`.
