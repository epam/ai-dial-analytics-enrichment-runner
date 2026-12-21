# Enrichment Runner 0.25 — upgrade notes

How to move a runner from **0.24** to **0.25**. A runner on an older build first follows
[`release-0.24-upgrade.md`](release-0.24-upgrade.md) to 0.24.

This release keeps the runner's memory bounded when a pipeline binds heavy inputs, such as whole request and
response bodies of tens of KiB to MiB per row. The ADAS contract does not change: a 0.25 runner works with the ADAS a
0.24 runner works with, and either can be upgraded first.

- **The heap is sized from the container** (§2). Deployments that set no JVM heap option get the container's memory
  limit less a reserve for the JVM's other memory, 576 MiB of 1 GiB, instead of a quarter of it, and the process exits
  on its first `OutOfMemoryError`. The container needs a memory limit of at least 1 GiB.
- **A scan page and a work item are bounded by bytes as well as rows** (§3), so a page of heavy rows is read in
  smaller pages rather than exhausting the heap. A single row too large to hold stalls its pipeline's scan instead of
  ending the process.

---

## 1. Upgrade procedure

### Before the window — on the old build

1. **Check the JVM options** the deployment sets in `JAVA_OPTS`, `JAVA_TOOL_OPTIONS` and `JDK_JAVA_OPTIONS` (§2).
   A deployment that sets a heap size keeps it. One that sets none gets the new default.
2. **Give the container a memory limit of at least 1 GiB, and set its memory request equal to it**, if it does not
   have them already. Without a limit the image sets no heap, and the JVM keeps its own default (§2).

### The window

1. **Deploy runner 0.25.** There is no migration.
2. The pod is Ready once the first pipeline sync succeeds, as before. ADAS needs no change.

### After the window

1. **Verify:**
   - the pod is Ready and `GET /v1/pipelines/cache` lists the pipelines you expect;
   - for a pipeline that binds heavy inputs, `runner.scan.page.limit` shows the limit its scan asks for, and
     `runner.scan.pages.oversize` how often a page had to be read again at half that limit;
   - `runner.executions.dead` stays flat once the rollout is over.

**No runner state is migrated or discarded.** Scan cursors, Class-1 positions, group state and queued work are
untouched. **Rollback** to 0.24 needs nothing beyond redeploying it.

---

## 2. Heap defaults

`docker-entrypoint.sh` adds two JVM options, each only when none of `JAVA_OPTS`, `JAVA_TOOL_OPTIONS` and
`JDK_JAVA_OPTIONS` sets it already (see [`configuration.md`](configuration.md#container-environment)):

| Option                        | Left out when the options already set                                            |
|-------------------------------|----------------------------------------------------------------------------------|
| `-Xmx<limit − reserve>`       | `-Xmx`, `MaxHeapSize`, `MaxRAMPercentage`, `MaxRAM`, `-Xms` or `InitialHeapSize` |
| `-XX:+ExitOnOutOfMemoryError` | `ExitOnOutOfMemoryError`, `CrashOnOutOfMemoryError` or `-XX:OnOutOfMemoryError`  |

**The heap is the memory limit less a reserve.** The entrypoint reads the container's limit from its cgroup and keeps
384 MiB plus a sixteenth of it for the JVM's memory outside the heap. Most of that memory (metaspace, code cache,
thread stacks, the compiler's native memory) is a few hundred MiB whatever the limit; only the collector's own
structures grow with the heap, by a few percent of it. A share of the container alone would leave too little room in
a small container and waste it in a large one. A 1 GiB container keeps a 448 MiB reserve and gets a 576 MiB heap; a
4 GiB one keeps 640 MiB and gets 3456 MiB. The heap is never less than a quarter of the limit, the JVM's own default.
With a limit under about 560 MiB the reserve does not fit, and that quarter is what the heap gets.

**Read what the image chose** in the line the container writes to standard error at startup, for example
`docker-entrypoint: maximum heap 576 MiB (container memory limit 1024 MiB less a 448 MiB reserve)`. A container
killed at its limit (`OOMKilled`) rather than ending on an `OutOfMemoryError` needs a larger limit, or an explicit
`-Xmx` that leaves more room outside the heap.

**To keep an existing setting**, do nothing: an `-Xmx` or `MaxRAMPercentage` already in any of the three variables
wins, and `JAVA_OPTS` is placed after the defaults on the launch line in any case. An `-Xms` alone also leaves the
maximum to the JVM, which refuses an initial heap above an explicit maximum but raises its own default to meet it. **To keep the JVM's own default**
of a quarter of the container, set `JAVA_OPTS=-XX:MaxRAMPercentage=25.0`.

**The container needs a memory limit.** With none, the image sets no heap and the JVM sizes it at a quarter of the
memory it detects, which is the node's, as 0.24 did.

**The first `OutOfMemoryError` ends the process**, and the orchestrator restarts it. Under 0.24 the JVM kept running
after one, without whichever threads had died mid-task. `-XX:+HeapDumpOnOutOfMemoryError` alone is not an exit
policy and keeps the exit default: the dump is written before the process exits.

## 3. Byte budgets for scan pages and work items

Three settings bound the memory one page and one work item hold, whatever `advanced.rows_per_scan` and
`advanced.rows_per_call` say (see [`incremental-scan`](../openspec/specs/incremental-scan/spec.md)):

- **`SCAN_MAX_PAGE_BYTES`** (default `16MB`). Scan pages are now parsed as they stream in, and a page whose body
  passes this budget is abandoned before it is held. The same cursor is read again with half the row limit, live and
  backfill alike, until the page fits. The smaller limit is remembered per pipeline until its declaration changes,
  and doubles again after a full page that used at most a quarter of the budget. It is held in memory: a restarted
  runner starts again from the declared limit and halves only where a page still passes the budget.
- **`SCAN_MAX_ROW_BYTES`** (default `64MB`, at least `SCAN_MAX_PAGE_BYTES`). A page of one row, where the halving
  ends, is read up to this ceiling. A single row past it is not read: the scan fire or backfill batch fails with a
  message naming the setting, and the pipeline's cursor stays at that row until its inputs are narrowed or the
  ceiling is raised. Every other pipeline keeps running. A dry run reads its sample under the same ceiling and answers
  **`422 trial_input_too_large`** past it.
- **`SCAN_MAX_CHUNK_BYTES`** (default `4MB`). A work item closes before the row whose inputs would take it past this,
  so it may hold fewer rows than `rows_per_call`, and always holds at least one. This bounds both the `task_data` a
  queued item stores and what a worker holds while it runs one. Group work items are unaffected: their member rows
  stay bounded by ADAS's own row and response-byte caps on `group-rows`.

A pipeline of ordinary rows never reaches these budgets, and pages and chunks exactly as before. A pipeline that binds
heavy inputs makes more, smaller scan requests and model-call work items; its throughput per page drops, and its
memory stays bounded.

---

## 4. Reference

### Migrations

None.

### Configuration

Added, optional:

| Variable               | Default | Effect                                                                     |
|------------------------|---------|----------------------------------------------------------------------------|
| `SCAN_MAX_PAGE_BYTES`  | `16MB`  | Byte budget for one scan page's response body (§3).                        |
| `SCAN_MAX_ROW_BYTES`   | `64MB`  | Byte ceiling for a page of one row; a row past it stalls the scan (§3).    |
| `SCAN_MAX_CHUNK_BYTES` | `4MB`   | Byte budget for one work item's inputs (§3).                               |

The image's launch line gains the heap defaults in §2. Nothing is removed. Descriptions are in
[`configuration.md`](configuration.md).

### Metrics

| Metric                       | Type    | Tags               | Meaning                                                        |
|------------------------------|---------|--------------------|----------------------------------------------------------------|
| `runner.executions.dead`     | counter | `task`             | Executions found dead, their process killed while they ran.    |
| `runner.scan.pages.oversize` | counter | `pipeline`, `lane` | Scan reads abandoned for passing `SCAN_MAX_PAGE_BYTES` (§3).   |
| `runner.scan.page.limit`     | gauge   | `pipeline`         | The row limit the pipeline's next scan page asks for (§3).     |

A `runner.executions.dead` count (`runner_executions_dead_total`) that keeps rising across restarts is a runner in a
crash loop. Its `execution dead` WARN lines name the task instances caught in it.

### API

`POST /v1/pipelines/{name}/try` can answer `422 trial_input_too_large` when its sample passes `SCAN_MAX_ROW_BYTES`.

### Contract

Unchanged.

### Probes

Unchanged: liveness `/actuator/health/liveness`; readiness and startup `/actuator/health/readiness`.
