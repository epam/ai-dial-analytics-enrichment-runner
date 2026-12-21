# Design

## Context

See proposal.md, "Why", for the failure this change answers. The code that shapes the approach:

- **Reads.** `AdasScanClient.scan` does `restClient.post()…retrieve().body(String.class)` and then
  `jsonMapper.readValue(body, ScanResponse.class)`. `AdasGroupFetchClient` and `AdasTrialInputClient` follow the
  same pattern. The ADAS `RestClient` sits on `SimpleClientHttpRequestFactory`, which uses `HttpURLConnection`.
- **Paging.** `PipelineScanExecutor.drain` loops pages up to `scan.max-pages-per-fire`. `BackfillExecutor.scanPage`
  issues the same call inside a version window. Both resolve the limit through `ScanProperties.resolveScanLimit`.
- **Chunking.** `ChunkBuilder.build` slices a page's kept rows into `ChunkPayload`s by `rows_per_call` only. The
  committers serialize each payload into `scheduled_tasks.task_data`.
- **Group rows.** ADAS's `group-rows` endpoint already caps its answer by rows and by response bytes, reporting
  `truncated` when it trims. The runner's group fetch is bounded there.
- **Dry run.** `DryRunService` reads its sample through `AdasTrialInputClient` on the request thread: at most five
  rows of a row-grain pipeline, or one group.
- **Scheduler.** db-scheduler catches anything an execution throws, an `OutOfMemoryError` included, and treats it
  as a failure. A process that dies leaves its executions picked; the next process finds them dead once their
  heartbeat is stale and revives them, and `SchedulerListener.onExecutionDead` fires for each.
- **Image.** `docker-entrypoint.sh` runs `exec java $DEBUG_OPTS $JAVA_OPTS -jar app.jar`. It sets no heap, so
  the JVM's ergonomic default applies: 25% of the container limit.

## Goals / Non-Goals

**Goals:**

- A single heavy pipeline cannot exhaust the heap through a scan page or a row-grain work item at default settings.
- A row too large to hold stalls its own pipeline's scan, visibly, rather than ending the process.
- No ADAS contract change. The runner bounds itself against any ADAS version it supports.

**Non-Goals:**

- **Byte caps inside ADAS.** ADAS still materializes and serializes the page it was asked for. Halving the
  runner's limit is also what relieves ADAS, from the second request on.
- **A runner-side byte bound on the group member fetch.** ADAS's `group-rows` answer is already capped by rows and
  response bytes. This change only stops buffering that response as a string.
- **Pausing a pipeline whose work keeps killing the process.** A guard that counts deaths per execution and pauses
  the pipeline would need persisted state, a second pause origin and a way to lift it. Once pages, rows and chunks
  are bounded, the known way for one pipeline to kill the process is gone, and a row past the ceiling already stalls
  its scan instead. The maintainers leave such a guard to a separate change, if a crash loop with another cause
  shows up; `runner.executions.dead` is what would show it.
- **Dropping or dead-lettering a row the runner cannot read.** A row past the ceiling is not skipped: the cursor
  holds at it until an operator narrows the pipeline's inputs or raises the ceiling. A runner that silently moved
  past a row would trade a visible stall for invisible loss.

## Decisions

### 1. Count bytes on the response stream, and abandon by exception

The scan client switches from `retrieve().body(String.class)` to `exchange(...)`. Inside the exchange it wraps
`response.getBody()` in a `ByteBudgetInputStream`. That stream counts the bytes read and throws
`PageTooLargeException` once the count passes the budget. Jackson reads `ScanResponse` straight from the stream
(`jsonMapper.readValue(InputStream, ScanResponse.class)`). The exception propagates out of the exchange, the
response is closed, and the half-built `ScanResponse` becomes garbage. The client's existing classification of
HTTP errors moves into the exchange callback unchanged: an error status raises the exception `retrieve()` raised,
a connection lost mid-body is still a transport failure, and a body that will not parse fails with a message that
names the response and where the parser stopped, but quotes none of it.

The page reader owns the retry: on `PageTooLargeException` with a limit above 1, it halves the limit and asks for
the same cursor again. An abandoned read does not count against `scan.max-pages-per-fire`, and the number of
halvings is at most log₂ of the limit.

*Alternatives.* A `Content-Length` pre-check is not enough on its own, because a chunked response carries no
length. Counting the bytes as they are read covers both cases. A Jackson streaming parse that stops at N bytes of
rows would keep a partial page. That breaks the scan's page-or-nothing commit, because the cursor names a page
boundary, not a row. Asking ADAS for a byte-capped page would need a contract change and an ADAS release in step.

### 2. A per-pipeline page-limit tracker, in memory

`ScanPageLimits` (a `@Component`) holds a `ConcurrentHashMap<String, Learned>`, where `Learned` is the limit and
the generation it was learned under. `limitFor(pipeline, generation, resolvedLimit)` answers
`min(learned, resolvedLimit)`. It answers `resolvedLimit` when nothing is learned or the generation differs.
`halve` stores the halved limit. `onPage` doubles the learned limit after a full page that used ≤ ¼ of the budget,
capped at the resolved limit. `ScanPageReader`, used by both `PipelineScanExecutor` and `BackfillExecutor`, reads
through it, so a backfill starts from what the live scan learned, and the reverse. The sync forgets the entry of a
pipeline that leaves the feed.

*Why in memory.* A restart costs at most log₂(limit) abandoned reads per heavy pipeline, and each read is bounded
by the budget. Persisting the limit would add a table and a staleness problem when the source data gets
lighter. The quarter-budget rule is the doubling's hysteresis: rows of roughly constant size cannot oscillate
between two limits.

### 3. A ceiling for the page of one row

The halving ends at a page of one row, which cannot be made smaller. That read gets its own, larger budget,
`scan.max-row-bytes`, so a row above the page budget is still read and its pipeline moves on. Past that ceiling the
reader throws `ScanRowTooLargeException`, which fails the fire or the backfill batch. The cursor stays, so the scan
stalls at the row, and the learned limit stays at one, so each later fire costs one bounded read. The exception is
in `ErrorMessages`' curated list: the failure line, the runtime view's last error and a backfill run's
`last_error` all say which setting to change.

*Why not read the row whole.* A row the heap cannot hold would end the process, and the scheduler would revive the
same read in the next one, which is the crash loop this change exists to end. Stalling one pipeline at a row it
cannot read, with a message that names the fix, keeps every other pipeline running. *Why a separate setting.* Tying
the ceiling to a multiple of the page budget would leave an operator who must read one large row with no way to
allow it except raising every pipeline's page size. The ceiling must be at least the page budget, or it would refuse
a row that a page of several rows may already carry; startup refuses that configuration.

### 4. Chunk by an exact serialized size, measured without a buffer

`ChunkBuilder` measures each kept row by writing its `inputs` map through the same `JsonMapper` into an output
stream that counts and discards bytes. That size is what the row adds to the chunk's persisted `task_data`, give
or take the envelope. The builder closes the current chunk when `rows_per_call` is reached, or when adding the
next row would pass `scan.max-chunk-bytes` while the chunk is non-empty.

*Alternative.* A heuristic walk that sums string lengths. It is cheaper, but it diverges from the persisted size
for nested and escaped values, and serializing a row costs little next to the DIAL call it feeds.

### 5. The dry run reads under the row ceiling

`DryRunService` passes `scan.max-row-bytes` to `AdasTrialInputClient`, and maps the abandoned read to
`DryRunInputTooLargeException`, answered `422 trial_input_too_large`. The sample is small by construction, but it
is read on a request thread, and with the image's exit-on-`OutOfMemoryError` default a sample the heap cannot hold
would end the process rather than fail the request. The row ceiling is the natural bound: any row the scan can read,
a dry run of one row can read too.

### 6. Heap defaults in the entrypoint, not the Dockerfile

`docker-entrypoint.sh` builds `HEAP_OPTS`. It appends `-XX:MaxRAMPercentage=75.0` unless the concatenation of
`JAVA_OPTS`, `JAVA_TOOL_OPTIONS` and `JDK_JAVA_OPTIONS` matches `-Xmx`, `MaxHeapSize`, `MaxRAMPercentage` or
`MaxRAM=`. It appends `-XX:+ExitOnOutOfMemoryError` unless one of them already sets an exit policy:
`ExitOnOutOfMemoryError`, `CrashOnOutOfMemoryError` or `-XX:OnOutOfMemoryError`. A bare
`-XX:+HeapDumpOnOutOfMemoryError` is not an exit policy, so it keeps the default. The launch line
becomes `exec java $HEAP_OPTS $DEBUG_OPTS $JAVA_OPTS -jar app.jar "$@"`, so an operator's `JAVA_OPTS` comes later
and wins anyway.

*Why 75%.* The runner has no off-heap cache. Metaspace, thread stacks for a few dozen threads, and direct
buffers fit comfortably in the remaining quarter of a 1 GiB container. *Why exit on `OutOfMemoryError`.*
db-scheduler would catch the error as an execution failure, but any other thread that hit it, such as a heartbeat
or a connection-pool housekeeper, may have died with it, leaving a process that looks alive and is not. A restart
is the state an orchestrator can see and recover. *Why in the entrypoint rather than a `JAVA_TOOL_OPTIONS` `ENV`.*
An `ENV` would be silently replaced by any deployment that sets the same variable for another flag, which is
exactly the case here.

### 7. Defaults

`scan.max-page-bytes = 16MB`, `scan.max-row-bytes = 64MB` and `scan.max-chunk-bytes = 4MB`, bound as Spring
`DataSize`. A 16 MiB page parses to a few times that in objects, which fits a 768 MiB heap next to three in-flight
executions. A 64 MiB ceiling admits any row of the sizes described in the proposal several times over, while one
such row in flight still fits that heap. A 4 MiB chunk still holds 25 rows of up to about 160 KiB each. That covers
the typical heavy row, and only the tail gets smaller chunks. All three are ceilings, not targets: a pipeline of
ordinary rows never reaches them, and its behaviour is unchanged.

## Risks / Trade-offs

- [An abandoned read would otherwise drain the rest of the response.] Spring's `SimpleClientHttpResponse.close()`
  drains the body so the connection can be reused, which costs network time though not heap. → The client closes
  the raw response stream first when it abandons a read, which drops that connection instead. The next request
  opens a fresh one, and a test pins that the client stays usable after an abandoned read.
- [A row past the ceiling stalls its pipeline until somebody acts.] → Intended, and visible: every fire fails with a
  message naming the setting, `runner.scan.pages.oversize` keeps rising for the pipeline, and its runtime view shows
  the error. Each stalled fire costs one read of up to the ceiling.
- [Exiting on `OutOfMemoryError` turns any heap exhaustion into a restart.] An allocation the budgets do not cover
  now ends the process where an execution failure might once have been survived, and a revived execution that
  exhausts the heap every time would restart the process repeatedly. → The budgets cover the known heavy reads, and
  `runner.executions.dead` makes a crash loop visible in the runner's own metrics rather than only in container
  restarts. `DB_SCHEDULER_THREADS` and `WORKER_ROW_PARALLELISM` remain the knobs for aggregate load.
- [A container with no memory limit.] The percentage is then of the node's memory, three times what the JVM's own
  default took. → The configuration reference and the upgrade guide require a memory limit, with the request set
  equal to it.
- [An operator setting `JAVA_TOOL_OPTIONS=-XX:+ExitOnOutOfMemoryError` without a heap flag.] → Each check is
  independent, so the image still adds `MaxRAMPercentage` and does not duplicate the exit flag.

## Migration Plan

1. Deploy the new image. There is no schema change.
2. Deployments that set no JVM options get a 75% heap. Deployments that set `-Xmx` or `MaxRAMPercentage` keep
   theirs. The upgrade guide says so, and it requires a memory limit with the request equal to it.
3. Rollback: redeploy the previous image. Nothing it reads has changed.

## Open Questions

- None open. Whether an abandoned body is drained was settled during implementation: Spring's response drains on
  close, so the client closes the raw stream first (see Risks).
