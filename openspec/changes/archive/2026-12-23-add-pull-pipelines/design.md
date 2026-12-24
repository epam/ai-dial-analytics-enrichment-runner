# Design

## Context

See `proposal.md` for the motivation. What shapes the approach:

- The contract with ADAS is fixed. It is specified in the ADAS repository, in the `pull-pipeline` and `enrichment-runtime`
  capabilities.
- The runner's classes are built around `enrich`: `PipelineDto`, `PipelineCache`, `PipelineRouting` and `PipelineSyncService`
  assume a transform, a cursor and work items. A `pull` pipeline has none of these.
- All `RestClient`s go through a `ClientHttpRequestInterceptor`. Spring buffers the whole request body before it calls one.
- `scheduled_tasks` is shared by all lanes, with three worker threads by default.
- A document can be tens of MB, and the default heap in a 1 GiB container is 576 MiB.

## Goals / Non-Goals

**Goals:**

- Keep the runner free of knowledge about the data: it never reads a member of the document.
- Leave the enrichment lanes as they are.

**Non-Goals:**

- Retrying within a run. The next cron run is the retry.
- Several active replicas. The document limit is per process, like the other in-memory limits.

## Decisions

**1. `pull` pipelines get their own model, cache and sync step.** A new `pull` package holds `PullPipeline`, `PullPipelineCache`
and `PullPipelineSync`, called by the existing poll after the `enrich` feed. The alternative, a third branch in
`PipelineRouting`, would put a declaration without a transform in front of the scan, backfill, spend and dead-letter code,
each of which would need a new check. With a separate cache those paths cannot see one. The listing and the runtime
view read both caches. A failing `pull` read is caught inside that step, so it cannot stop enrichment.

**2. Two tasks: a recurring `pull-run` and a one-time `pull-confirm`.** Both use the pipeline's name as instance id, which
allows one waiting fetch per pipeline. `pull-confirm` stores `{pipelineName, generation, createdAt, digest}` and is due at
`now + confirm_after_seconds`; until then it is only a row. `pull-run` skips its fire when a `pull-confirm` row exists, picked
or not. Rescheduling the recurring task with changed data would need one row fewer, but would lose the cron's next time
and make "is a fetch waiting" a question about the data. Both run at db-scheduler's default priority for recurring
tasks, above the compute lanes: a run is short and rare, and a backlog must not delay it.

**3. The confirm task never retries on its own.** db-scheduler repeats a failed one-time task every few minutes for ever. Its
failure handler therefore removes the row, except for a held condition (feed not read yet, incompatible ADAS) and a
missing permit, which put it back. A dead execution is revived, which is safe: ADAS answers `unchanged` if the first
attempt was applied.

A due `pull-run` is held under the same conditions instead of being skipped. db-scheduler starts a run that came due while the
runner was down as soon as it is back, before the feed is read, so skipping it would cost a daily pipeline a whole day. For
the same reason only another cron moves the next run: a new `generation` alone would move a held run, or one an operator
asked for, to the next cron time, and a run reads its declaration when it starts anyway.

**4. A dropped fetch is dropped twice.** The sync removes `pull-confirm` rows that no longer match an enabled pipeline's
`generation` and `created_at`. The task checks the same when it starts, for a change synced while it was being picked.
What neither sees, ADAS refuses by `generation`. `created_at` lives in the task data, so no table is needed.

**5. The document is validated, not parsed.** The body is read through the byte limit into chunks. A streaming JSON parser
then walks over it once and checks that it is one object with nothing after it. The request is three pieces: `{"generation":4,
"document":`, the chunks, `}`, with the other members in the first piece, written by the JSON library. Walking the body
is what makes the splice safe: a body cannot close the envelope early. It is decoded as strict UTF-8, because a body in
UTF-16 is valid JSON to a parser but not inside a UTF-8 envelope. A tree or a map would need several times the memory and
would have to be configured to keep digits.

**6. Snapshots go through a client that streams.** With the interceptor, a document would be held up to three times: ours,
Spring's buffer and its copy. So the contract check moves into one component used in two ways: by the existing interceptor,
and by a request-factory wrapper for the snapshot client, which sets the header and checks the echo without touching the
body. Both record the same verdict. The snapshot client and the source clients use the JDK's `HttpClient` over HTTP/1.1:
it streams a body with a known length, never follows a redirect when told so, and reports a `401` while streaming, all of
which `HttpURLConnection` gets wrong. `CallTimingLog` gets a form that takes no body.

**7. One permit covers a document's whole life.** A semaphore of `pull.max-concurrent-documents` is tried, never waited for,
just before the fetch, and released after ADAS's answer. A scheduled task without a permit throws a held-work exception,
and the failure handler reschedules it 5 seconds later without raising the failure count. Waiting inside the task would
occupy worker threads. The default is 1: it bounds the worker threads `pull` can take, and ADAS needs several times a
document's size to handle one. `pull.max-response-bytes` defaults to 60MB, below ADAS's 64MB request limit, so that a
document too large is normally refused here, with a clear message, before anything is sent.

**8. No retry inside a run.** The contract allows posting the same body again after `503`. That would hold the document and
a thread during a backoff, to gain at most one cron interval. An unchanged run is cheap, so the documentation advises a cron
several times more frequent than the data needs, and "run now" covers the rest.

**9. The dry run asks ADAS before it calls the source.** ADAS checks the caller, the declaration and `pull-sources` only when a
snapshot arrives. A disabled pipeline may name any path, so fetching first would let its author use the source's key on a
path nobody approved. The dry run therefore sends `snapshot/preview` twice under the caller's credential, first with an
empty `document`. ADAS checks the declaration before the document, so `snapshot_invalid`, `snapshot_format_unsupported` or
`snapshot_stale` means that everything else passed; any other refusal is the final answer. Reading `/v1/settings/pull-sources`
instead was rejected: it is outside `/v1/pipelines`, carries no contract echo, and would copy ADAS's rule. An approval
needs no such call, because ADAS keeps an enabled pipeline's pair on the list.

**10. The dry run and the approval read the declaration from ADAS.** They call `GET /v1/pipelines/{name}?view=compiled` as the
caller. The cache holds no incomplete draft and may be one poll behind, and its `generation` must match.

**11. No fallback to the runner's credential.** The `llm` dry run sends the service key when the request carried none. Here it
would let an anonymous caller approve a held change with the runner's rights, so nothing is sent. With `security.mode=none` on
both sides everything still works.

**12. `run` is asynchronous, `try` and `approve` are not.** Run now moves the recurring task's next time to now, which keeps one
execution per pipeline and works for a confirmation 90 seconds later. The other two answer with what ADAS said, so they run
on the request thread, under a permit. The digest for an approval comes from the dry run: that is where the operator sees
the change it stands for, and the runner need not show digests anywhere else.

**13. Connections are a map, with `dial-core` declared in advance.** A name with a dash cannot be given by an environment
variable, so `application.yml` declares `pull.connections.dial-core` with `PULL_DIAL_CORE_BASE_URL` and
`PULL_DIAL_CORE_API_KEY`, both empty by default. Other connections go into an external configuration file, as identity
providers do. The properties class redacts the key in `toString()`.

**14. A dry run's and an approval's answers are passed on as bytes.** Reading them into numbers and writing them again would
round `before` and `after` values.

**15. The contract version is raised last.** Until then the code can be reviewed and tested without breaking a pairing with a
released ADAS.

## Risks / Trade-offs

- [The dry run relies on ADAS checking the declaration before the document] → ADAS specifies that order for a run and
  follows it in the preview too. If it changed, the source would be called before the refusal; nothing would be written or
  shown. A test in the end-to-end runbook covers it.
- [ADAS may refuse a large body before it is fully sent, and the runner may then see a broken connection instead of
  `413`] → The runner's own limit is lower by default. The documentation says to keep it so.
- [One slow source delays every other `pull` pipeline] → The request timeout covers the whole fetch and is 30 seconds by
  default. The limit of documents can be raised with the heap.
- [A cron shorter than the wait skips most of its fires] → Harmless; the documentation says to leave more time between runs.
- [The digest is stored in `scheduled_tasks` for the length of the wait] → The contract needs it there. It is a hash, and it
  is neither logged nor shown.
- [A name moves from an `enrich` to a `pull` pipeline] → The first leaves its feed and is treated as deleted; the second
  starts with no state of its own. Its old cursor row stays and is reset by `created_at` if the name becomes `enrich` again.

## Migration Plan

1. Release with the matching ADAS: scale the runner to 0, deploy ADAS, deploy the runner.
2. Nothing runs by itself: no connection is configured, and ADAS has no `pull` pipeline.
3. Per source: configure the connection, give the runner's identity write access to the target, then follow the ADAS guide.

Rollback: disable the `pull` pipelines, then deploy both older services. Rows of the two tasks may stay; an older runner
does not know them, never executes them, and its scheduler deletes them after two weeks.
