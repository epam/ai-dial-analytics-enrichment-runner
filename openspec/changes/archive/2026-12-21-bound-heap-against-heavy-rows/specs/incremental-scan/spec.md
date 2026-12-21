## ADDED Requirements

### Requirement: A scan page is bounded by bytes as well as rows

The runner SHALL stop reading a scan page once its response body passes `scan.max-page-bytes`, keep nothing it
read, and request the same cursor again with half the limit it asked for, rounded down. A page requested with a
limit of one row SHALL be read up to `scan.max-row-bytes` instead, which SHALL be at least `scan.max-page-bytes`.
When that one-row page passes `scan.max-row-bytes`, the runner SHALL abandon it too and fail the scan fire or
backfill batch with a message naming the setting. The cursor SHALL then stay where it was, so the pipeline's scan
stalls at that row until its declaration or the setting changes, and the process SHALL keep running. The live scan
and a backfill's pages SHALL obey the same budgets.

#### Scenario: An oversize page is asked for again with half the limit

- **GIVEN** a row pipeline whose next 1000 rows together pass `scan.max-page-bytes`, and whose next 250 rows fit
- **WHEN** a scan fire requests a page of 1000 rows
- **THEN** the runner abandons that read once it passes the budget, asks for the same cursor with a limit of 500,
  abandons that read too, and commits the page it receives for a limit of 250

#### Scenario: An abandoned page leaves no trace

- **GIVEN** a scan read abandoned because it passed the page budget
- **WHEN** the fire continues
- **THEN** the cursor is where it was before that read, and the read enqueued no work, dead-lettered no row and
  marked no group

#### Scenario: An abandoned read does not spend the fire's page budget

- **GIVEN** `scan.max-pages-per-fire` of 1 and a first read abandoned for its size
- **WHEN** the retried read fits
- **THEN** the fire commits that one page

#### Scenario: A row larger than the budget is still read

- **GIVEN** a row at the cursor whose own size passes `scan.max-page-bytes` but stays within `scan.max-row-bytes`
- **WHEN** the halving reaches a limit of one row
- **THEN** the runner reads that one-row page whole and processes it, so the pipeline does not stall behind it

#### Scenario: A row past the row ceiling stalls the scan without ending the process

- **GIVEN** a row at the cursor whose own size passes `scan.max-row-bytes`
- **WHEN** the halving reaches a limit of one row and that read passes the ceiling
- **THEN** the fire fails with a message naming `scan.max-row-bytes`, nothing is committed, the cursor stays at that
  row, and the runner keeps running every other pipeline
- **AND** the pipeline's next fire asks for one row and fails the same way, until its inputs are narrowed or the
  ceiling is raised

#### Scenario: A row ceiling below the page budget is refused at startup

- **GIVEN** `scan.max-row-bytes` set below `scan.max-page-bytes`
- **WHEN** the runner starts
- **THEN** startup fails with a message naming both settings

#### Scenario: A backfill obeys the same budget

- **GIVEN** a bounded backfill run whose page for the declared limit passes `scan.max-page-bytes`
- **WHEN** the backfill batch requests that page
- **THEN** it abandons the read and asks again with half the limit, exactly as the live scan does

#### Scenario: A page within the budget is read once

- **GIVEN** a pipeline whose page for its declared `rows_per_scan` stays under `scan.max-page-bytes`
- **WHEN** a scan fire runs
- **THEN** each page is requested once, with the declared limit, as it was before the budget existed

### Requirement: A pipeline's page limit adapts to the size of its rows

The runner SHALL remember, per pipeline, the smaller limit a page budget forced. It SHALL request that limit on
later pages of the pipeline's live scan and backfills alike. It SHALL double the remembered limit after a full
page that used at most a quarter of the budget, never past the pipeline's resolved `rows_per_scan`. The limit
SHALL be held in memory and forgotten when the pipeline's generation changes.

#### Scenario: The next fire starts from the remembered limit

- **GIVEN** a pipeline whose pages were halved to a limit of 125 during one fire
- **WHEN** its next fire scans
- **THEN** its first request asks for 125 rows rather than its resolved `rows_per_scan`

#### Scenario: A backfill starts from the live scan's limit

- **GIVEN** a pipeline whose live scan has halved its limit to 125
- **WHEN** a backfill batch of the same pipeline requests a page
- **THEN** it asks for 125 rows

#### Scenario: Lighter rows win the limit back

- **GIVEN** a pipeline with a remembered limit of 125 and a resolved `rows_per_scan` of 1000
- **WHEN** it reads a full page of 125 rows that used no more than a quarter of `scan.max-page-bytes`
- **THEN** its next request asks for 250 rows, and repeated light pages raise it no higher than 1000

#### Scenario: A changed declaration forgets the remembered limit

- **GIVEN** a pipeline with a remembered limit below its resolved `rows_per_scan`
- **WHEN** the sync observes a new generation for it
- **THEN** its next request asks for the new declaration's resolved `rows_per_scan`

#### Scenario: A restart learns the limit again

- **GIVEN** a pipeline whose limit had been halved before the runner restarted
- **WHEN** its first fire after the restart scans
- **THEN** it asks for its resolved `rows_per_scan` and halves again only if that page passes the budget

### Requirement: A work item is bounded by bytes as well as rows

When it splits a page into work items, the runner SHALL close a chunk before a row whose mapped inputs would take
the chunk's estimated size past `scan.max-chunk-bytes`. A chunk may therefore hold fewer rows than the pipeline's
`rows_per_call`. A chunk SHALL always hold at least one row, and rows SHALL keep their page order across chunks.

#### Scenario: Heavy rows are spread over smaller chunks

- **GIVEN** a pipeline with `rows_per_call` of 25 and a page of ten rows whose mapped inputs are each estimated at
  40% of `scan.max-chunk-bytes`
- **WHEN** the page is chunked
- **THEN** it becomes five chunks of two rows each, in page order, and every kept row is in exactly one chunk

#### Scenario: A row larger than the budget gets a chunk of its own

- **GIVEN** a row whose mapped inputs alone pass `scan.max-chunk-bytes`
- **WHEN** its page is chunked
- **THEN** that row is a chunk by itself, and the rows before and after it are chunked as usual

#### Scenario: Light rows still chunk by row count

- **GIVEN** a pipeline with `rows_per_call` of 25 and a page of 100 rows whose inputs together stay under the budget
- **WHEN** the page is chunked
- **THEN** it becomes four chunks of 25 rows each, as before the budget existed

#### Scenario: A backfill page is chunked under the same budget

- **GIVEN** a backfill page of heavy rows
- **WHEN** it is chunked
- **THEN** its chunks obey `scan.max-chunk-bytes` exactly as a live page's do
