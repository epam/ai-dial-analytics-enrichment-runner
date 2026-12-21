## ADDED Requirements

### Requirement: A dry run's sample is bounded by bytes

The runner SHALL read a dry run's trial input under `scan.max-row-bytes`, the ceiling the scan applies to a single
row. When the trial input's body passes it, the runner SHALL abandon the read before the sample is held and refuse
the dry run with HTTP 422 `trial_input_too_large`, with a message naming the setting, and SHALL make no DIAL call.
The sample is read on a request thread, so one the heap cannot hold would otherwise end the process rather than
fail the one request. Any single row the scan can read, a dry run of one row can read too.

#### Scenario: A sample past the ceiling is refused before any call

- **GIVEN** a pipeline whose trial input for the requested sample passes `scan.max-row-bytes`
- **WHEN** it is dry-run
- **THEN** the response is HTTP 422 `trial_input_too_large` naming `scan.max-row-bytes`, no DIAL call is made and
  nothing is charged to the pipeline's spend

#### Scenario: A sample within the ceiling is evaluated as before

- **GIVEN** a pipeline whose trial input stays within `scan.max-row-bytes`
- **WHEN** it is dry-run
- **THEN** its rows or group are evaluated exactly as they were before the ceiling existed
