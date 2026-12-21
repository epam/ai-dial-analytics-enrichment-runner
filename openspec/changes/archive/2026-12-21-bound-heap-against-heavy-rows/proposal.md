## Why

The runner sizes all of its memory use in rows: a scan page holds up to `rows_per_scan` rows, and a work item up
to `rows_per_call`. Nothing bounds the bytes those rows carry. A row-grain pipeline whose inputs bind whole request
and response bodies (`dial_usage_log_payload.request_body_full`, `response_body`) carries tens of KiB per row on
average and several MiB at the tail. At the default page size of 1000 rows, one page is tens of MiB on the wire.
The scan client then holds it several times over: the whole body as a `String`, then the parsed rows. The image
ships no heap setting, so the JVM's default heap is a quarter of the container's memory, and it runs out of heap.

A crash also repeats. db-scheduler revives the execution that was running when the JVM died, and the revived
scan asks ADAS for the same page from the same cursor. The cursor never advances, so the runner restarts
indefinitely, and every other pipeline stops with it. Bounding what one page and one work item hold is what ends
that loop: the page that killed the process is read in smaller pages after the restart.

ADAS used to keep such pages away from the runner by accident: its own read budget refused the scan. Recent ADAS
fixes made those scans succeed, so the runner must now bound its own memory.

## What Changes

- **Scan pages are parsed as they stream in.** The scan client no longer reads the whole response body into a
  `String` before parsing it. The other ADAS reads that carry source rows (group rows and trial input) do the same.
- **A scan page is bounded by bytes as well as rows.** New `scan.max-page-bytes` (`SCAN_MAX_PAGE_BYTES`, default
  `16MB`). A page that grows past the budget while it is being read is abandoned. The runner then asks for the same
  cursor again with half the limit, and remembers the smaller limit for that pipeline. The live scan and a backfill
  share this behaviour.
- **A single row has a ceiling.** New `scan.max-row-bytes` (`SCAN_MAX_ROW_BYTES`, default `64MB`, at least
  `scan.max-page-bytes`). A page of one row, where the halving ends, is read up to this ceiling. A row past it is not
  read: the fire or backfill batch fails with a message naming the setting, and the cursor stays at the row. The
  pipeline's scan stalls there, visibly, instead of the process dying on it and restarting indefinitely.
- **A work item is bounded by bytes as well as rows.** New `scan.max-chunk-bytes` (`SCAN_MAX_CHUNK_BYTES`, default
  `4MB`). A chunk closes when the next row would take it over the budget, so it may hold fewer rows than
  `rows_per_call`. A chunk always holds at least one row. This bounds both what a queued work item persists and
  what a worker holds while processing it.
- **A dry run's sample is bounded by bytes.** The trial-input read is abandoned past `scan.max-row-bytes`, and the
  dry run answers `422 trial_input_too_large`. It is read on a request thread, where running out of heap would end
  the process rather than fail the request.
- **The image sizes the heap from the container's memory.** `docker-entrypoint.sh` launches the JVM with
  `-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError` unless `JAVA_OPTS`, `JAVA_TOOL_OPTIONS` or
  `JDK_JAVA_OPTIONS` already sets the heap or that flag. The container needs a memory limit for the percentage to
  mean anything.
- New metrics:
  - scan reads abandoned for their size;
  - the effective page limit per pipeline;
  - executions found dead, per task, so a crash loop shows in the runner's own metrics.

## Capabilities

### New Capabilities

(none)

### Modified Capabilities

- `incremental-scan`: new requirements bound a page by bytes, with an adaptive limit shared with backfill and a
  ceiling for a single row, and bound a chunk by bytes.
- `pipeline-dry-run`: a new requirement bounds the trial-input read and adds `422 trial_input_too_large`.
- `runner-ops`: "Runner metrics exposed via Prometheus" adds the memory-guard metrics.
- `service-runtime`: new requirements add the image's heap defaults and parsing source-row responses as they stream
  in.

## Impact

- **Code:** `AdasScanClient`, `AdasGroupFetchClient` and `AdasTrialInputClient` parse from the stream. Changed in
  step:
  - `ScanProperties`, and a new per-pipeline page-limit tracker and page reader used by `PipelineScanExecutor` and
    `BackfillExecutor`;
  - `ChunkBuilder`, which splits chunks by bytes;
  - `DryRunService` and `DefaultExceptionHandler`, for the bounded trial input;
  - `ExecutionMdcListener` and `RunnerMetrics`, for the new metrics;
  - `PipelineSyncService`, which forgets a removed pipeline's learned limit.
- **Schema:** none.
- **Image:** `docker-entrypoint.sh` gains heap defaults. A deployment that already sets `-Xmx`,
  `MaxRAMPercentage` or `ExitOnOutOfMemoryError` keeps its own value.
- **API:** `POST /v1/pipelines/{name}/try` can answer `422 trial_input_too_large`. Nothing else changes.
- **ADAS:** no contract change. An abandoned page appears in ADAS's log as a client abort.
- **Docs:** `docs/configuration.md` gets the Scan rows, the heap defaults and the memory-limit requirement. The next
  release's upgrade guide records the heap default and the new keys.
