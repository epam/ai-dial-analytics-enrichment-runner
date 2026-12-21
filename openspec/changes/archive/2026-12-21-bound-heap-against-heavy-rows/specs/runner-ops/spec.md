## MODIFIED Requirements

### Requirement: Runner metrics exposed via Prometheus

The runner SHALL expose its own operational metrics on the Prometheus scrape endpoint, covering every lane it
executes rather than only the row path:

- gauges for pipelines cached, **pipelines stopped**, pipelines refused as unexecutable, **pipelines paused and
  pipelines paused by the circuit breaker**, DLQ size, and **queue depth per task name** — a single summed depth
  cannot answer which lane is backed up, which is the only question depth is asked for. The cached count includes
  stopped pipelines, so cached minus stopped is the number the runner is running. With the operator pause gone
  the two paused gauges count the same set, every pause being the breaker's; both SHALL remain, so dashboards and
  alerts written against either keep working;
- per-pipeline gauges for scan lag and **current-day spend**, so an approaching budget is visible before it pauses
  a pipeline;
- group gauges for active-group count, dirty backlog, and groups declined on their cost ceiling — the signals
  that distinguish a group path that is stuck from one that is quiet;
- a timer for DIAL call latency with success and error counters, plus a **distinct rate-limit (429) counter**;
  a 429 SHALL also remain in the error total, since it is a failed call and removing it would make the error
  rate under-report;
- timers for the readiness sweep's duration and counters for its enqueue rate and for group-worker throughput;
- Class-1 counters for **rows written per pipeline** and tick failures, which are that lane's only throughput and
  failure signals since it has no queue and no dead-letter queue — a summed total cannot say which pipeline stopped
  writing;
- a **cursor-stall counter per lane**, for a drain that halted because the cursor did not advance: that halt
  raises no error, so without it a pipeline can stop making progress with every other signal reading healthy;
- a **backfill batch-failure counter per pipeline**, for the one lane that retries without an attempt budget:
  a batch that can never succeed re-issues indefinitely while the run reads `running` and holds that
  pipeline's conflict, and none of the counters above fires for an ADAS rejection or a serialization
  failure. A held batch is not counted, being a condition waited out rather than a failure;
- **memory-guard signals**: a counter of scan reads abandoned for passing `scan.max-page-bytes` or
  `scan.max-row-bytes`, per pipeline and lane (`live` or `backfill`); a per-pipeline gauge of the page limit the scan
  currently requests; and a counter of executions found dead, per task. A crash loop otherwise shows only as
  container restarts, outside the runner's own metrics, and a pipeline whose pages are being halved reads as merely
  slow.

#### Scenario: Runner gauges are scrapeable

- **WHEN** `GET /actuator/prometheus` is requested
- **THEN** the response includes the runner's own metrics (e.g. `runner_pipelines_cached`)

#### Scenario: Queue depth distinguishes the lanes

- **GIVEN** work items pending for more than one task
- **WHEN** the Prometheus endpoint is scraped
- **THEN** depth is reported per task name rather than as a single total

#### Scenario: Rate-limit pressure is distinguishable from model failure

- **WHEN** a DIAL call is rejected with 429
- **THEN** a rate-limit counter increments and the call is also counted as an error

#### Scenario: A breaker pause is countable on its own

- **GIVEN** one pipeline auto-paused by the breaker
- **WHEN** the Prometheus endpoint is scraped
- **THEN** the paused total and the auto-paused gauge each count it once

#### Scenario: A stopped pipeline is counted apart from the running ones

- **GIVEN** three cached pipelines, one of them disabled in ADAS
- **WHEN** the Prometheus endpoint is scraped
- **THEN** the cached gauge reads 3 and the stopped gauge reads 1, and neither paused gauge counts the stopped one

#### Scenario: A stuck backfill is visible in the metrics

- **GIVEN** a backfill batch that fails repeatedly for a permanent reason
- **WHEN** the Prometheus endpoint is scraped
- **THEN** that pipeline's backfill batch-failure count is rising while its run still reports running

#### Scenario: A crash loop is visible in the metrics

- **GIVEN** an execution found dead after each of several restarts
- **WHEN** the Prometheus endpoint is scraped
- **THEN** the dead-execution counter for its task has risen by one per restart

#### Scenario: Halved pages are visible in the metrics

- **GIVEN** a pipeline whose scan read was abandoned for passing the page budget and retried with half the limit
- **WHEN** the Prometheus endpoint is scraped
- **THEN** that pipeline's abandoned-read counter for its lane has risen, and its page-limit gauge reads the
  halved limit
