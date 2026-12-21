# ADR-0033: Durable async job execution on Postgres

- **Status:** Accepted
- **Date:** 2026-06-28
- **Deciders:** bigpuritz, devtank42 (with Claude)

## Context

The document-review core introduces the first real background work in qnop:

- **Ingest extraction** — turning an uploaded binary into the canonical `RenderedDocument` ([ADR-0032](0032-document-representation-and-rendering-pipeline.md)) is too slow to block the upload response.
- **Re-anchoring** — on a new version, every open annotation is re-resolved against the new text layer ([ADR-0009](0009-multi-layer-annotation-anchoring.md)); we decided this runs **asynchronously** so the version is visible immediately while anchors "catch up".
- **Inter-version diff** — computed off the extracted layers ([ADR-0034](0034-inter-version-diff.md)), potentially large.

These are **data-critical**: losing a re-anchoring job would leave annotations stranded `PENDING` forever. We have PostgreSQL and ShedLock ([ADR-0029](0029-distributed-scheduler-locks.md)); Redis and a message broker are deliberately deferred ([ADR-0013](0013-redis-and-search-deferred.md)).

## Decision

**A durable, Postgres-backed job queue using the transactional-outbox pattern — no Redis, no broker.**

- A `job` table holds work items with `type`, `payload` (jsonb), `status` (`PENDING → RUNNING → DONE | FAILED`), `attempts`, `run_after`, and an optimistic `version`.
- **Enqueue is transactional with the triggering write.** Uploading a version writes the `DocumentVersion` *and* its extraction job in the same DB transaction — the job cannot be lost if the request succeeds, and cannot fire if it rolls back.
- A **worker poll-loop** claims due `PENDING` jobs (`SELECT … FOR UPDATE SKIP LOCKED`), runs the handler, and marks `DONE`/`FAILED` with **retry + capped exponential backoff**; the poller's scheduling is coordinated across instances by **ShedLock** (ADR-0029), so multiple app nodes don't double-run the cron tick.
- **Handlers are idempotent.** A job may run more than once (crash after work, before commit); each handler is written to be safe on replay (e.g. re-anchoring recomputes placements deterministically).
- It is a **generic** facility (`JobType` + a registered handler per type), not re-anchoring-specific — extraction, re-anchoring, and diff are its first three consumers.

## Consequences

- A version upload returns immediately; extraction and re-anchoring complete in the background and surface their results (placement lifecycle, diff cache) when done.
- Jobs survive restarts and crashes — the durability the data-criticality demands; `@Async`/in-memory executors cannot offer this.
- No new infrastructure: reuses Postgres + ShedLock, keeping ADR-0013 intact. The trade-off is more in-house code (table, poller, retry/backoff, idempotency) than an off-the-shelf queue, and polling latency in the seconds range (fine for ingest/re-anchoring; not a low-latency bus).
- The workflow couples cleanly: a version with `PENDING` placements is "not yet decidable", so `FINALIZED` (zero open annotations, [ADR-0011](0011-review-workflow-state-model.md)) is only reachable once its jobs complete.
- When real-time presence arrives (Phase 2) and Redis enters the stack, a broker-backed queue can supersede this for low-latency needs; durable bulk work can stay here.

## Alternatives considered

- **Spring `@Async` + thread pool.** Rejected: in-memory; a crash/restart mid-job loses the work and strands annotations `PENDING` permanently — unacceptable for re-anchoring.
- **Redis / RabbitMQ / Kafka queue.** Rejected for now: pulls a broker into the On-Prem story early, against ADR-0013; Postgres-backed queues are well-proven at this scale (`FOR UPDATE SKIP LOCKED`).
- **Spring Batch / Quartz.** Rejected: heavier than needed; we want a small, explicit, idempotent job table, not a scheduling framework.

## Amendment (2026-07-04, issue #314)

One refinement to the execution model; it refines, not reverses, the decision above.

- **The job runner no longer holds a transaction across the handler.** The original `runOne` was `@Transactional`, so *handler effects and the `DONE` write committed atomically*. That was tidy but made the extraction handler pin a pooled DB connection for the entire S3 fetch + PDF parse (seconds); under concurrent uploads that exhausts the pool. `runOne` is now **non-transactional**: the handler runs with **no ambient transaction**, does its slow I/O connection-free, and owns the transaction around *its own* writes (the extraction handler's `READY`/`FAILED` writes moved into a small `DocumentExtractionWriter` bean so the `@Transactional` boundary is a real proxy call; the re-anchoring handler's `handle` is now itself `@Transactional`). `DONE` is then marked in a separate short transaction.
- **The outbox guarantee is unchanged, and safety now rests entirely on idempotency.** The extraction→re-anchor enqueue still shares the `READY` write's transaction (outbox intact). What changes is that handler-effects and `DONE` are no longer one atomic unit — a crash in the gap re-runs the job, and the pre-existing, already-mandatory **idempotency** contract (a replay observing the terminal state is a no-op) covers that window. This trades a strong-but-costly atomicity for a brief connection hold, keeping the durability the data-criticality demands.

## Amendment (2026-12-07, #1048): one worker per instance, with a heartbeat lease

The poller held a cluster-wide ShedLock (`jobQueuePoller`), so one instance ran every job, one
after another: adding instances added no throughput, and `SKIP LOCKED` never met a competitor.
Worse, the claim stamped a whole batch of 20 at once, nothing refreshed a running job, and the
reaper reset every `RUNNING` row older than five minutes — so a batch that took longer was claimed
again by another instance while the first still ran it.

- **Per-instance workers.** Every instance polls on a thread of its own, without a lock. It claims
  **one** job at a time (`SELECT … FOR UPDATE SKIP LOCKED LIMIT 1`, then `RUNNING`) and runs it, up
  to 20 per tick, so instances share the queue and no job sits claimed but not started.
- **Lease.** The claim records its instance in `job.locked_by` (migration 0047) and sets
  `updated_at`. While the handler runs, a second thread refreshes `updated_at` every quarter of the
  lease (`QNOP_JOBS_LEASE`, default two minutes, at least one minute). The reaper — still under ShedLock, as it is one
  statement for the cluster — returns a `RUNNING` job to `PENDING` only when its lease has run out,
  that is, when its instance stopped heartbeating.
- **Ownership.** `DONE` is written only while `locked_by` is still this instance, and a failure is
  recorded only then. A worker whose lease was lost mid-run logs it and writes nothing over the
  instance that now runs the job. Losing the lease does not stop the handler, so the two runs can
  **overlap**: handler idempotency must hold for concurrent runs, not only for a re-run afterwards
  (the existing handlers write first-writer-wins). Claim and reaper bump the row version.
- **Exhausted jobs.** A job whose lease expires on its last attempt — its worker died, or the
  handler threw an `Error` that skipped the bookkeeping — becomes `FAILED` instead of looping
  through the reaper forever.
- **Health and metrics.** The `stale` count is the reaper's own predicate on the database clock:
  exactly the jobs it would reclaim now.
- **Database clock.** Claim, heartbeat, completion and reaper use `now()`. Enqueue and retry
  backoff still set `run_after` from the instance's clock; skew only delays such a job by the skew.
- **Rolling updates.** `locked_by` is additive and nullable. A previous-release reaper reclaims on
  `updated_at` older than five minutes, which a heartbeating job never is; a previous-release
  claim leaves `locked_by` empty and never heartbeats; the reaper keeps the old five-minute
  threshold for such ownerless jobs, so a rolling update does not shorten their tolerance, and a new
  worker never runs or completes them.
- **Stopping.** The worker stops claiming when the context starts to close, before the web server
  drains. On destruction it waits up to 30 seconds for the running job, heartbeating meanwhile, and
  never interrupts it. A job still running after that — or failing because shutdown pulled the
  database away — is not recorded as a failed attempt; it is left to its lease.
- **Rolling-update leftovers.** Two corner cases remain while both releases run and are accepted:
  a previous-release job held past five minutes is reaped and claimed by a new worker, after which
  the old worker's failure bookkeeping (it predates the owner check) can overwrite the new run's
  state; and a previous-release reaper does not clear `locked_by`, so a job it reclaimed and a new
  worker claims is protected only by the new lease. Both need a job running past the old five-minute
  threshold during the update window; idempotent handlers keep the outcome correct.

## Amendment (2026-12-21, #1058): notifications and published events are jobs too

Review notifications (mail and in-app), team invitation notifications and the published event
stream (ADR-0059) ran as `@Async` `AFTER_COMMIT` listeners on in-memory executors. An instance that
stops, which is routine during rolling updates and scale-down, lost whatever was still queued there.
They now go through the job queue:

- **Outbox.** The listener stores the event as a job where the event is published, inside the
  transaction of the action that raised it: `review.notification`, `team.invitation-notification`,
  and `review.published-event`. The last one is stored only when a `PublishedEventListener` is
  installed, so Community writes no extra rows for it. A rolled-back action stores nothing; a
  committed one is not lost. The flip side: a failure to write the job fails the action itself,
  as any other write in its transaction would.
- **Run after commit.** `JobEnqueuer.enqueueAndRunAfterCommit` also announces the job, and after the
  commit the instance that wrote it claims the job by id and runs it on one of two threads of its
  own, with the same lease, heartbeat and failure bookkeeping as a polled job. The claim by id
  does not check `run_after`, which comes from the instance's clock: an instance ahead of the
  database would otherwise miss its own job. A notification
  therefore goes out as fast as before, not on the next poll. When that instance is stopping, the
  hand-over queue (200) is full, or another worker got there first, the job simply waits for any
  instance's poller. Extraction and re-anchoring keep the plain `enqueue`.
- **Payload.** A review event is stored as `{"kind", "occurredAt", "event"}`. `kind` is a name of
  its own, not the class name, because one release reads what the previous one wrote. A published
  event's `occurredAt` is now the time the action happened, not the time it was delivered.
- **Delivery semantics.** The job protects against losing the *instance*, not against a failing
  *channel*. A notification job that fails before it delivers (the database) is retried with
  backoff. A channel that fails during delivery — an SMTP outage — is still caught, logged and
  not retried, exactly as before, because a retry of the whole job would repeat the in-app
  notification and the mails that did go out; retrying per channel is a follow-up (#1062). A crash
  between a send and `DONE` sends again, so delivery is at least once. A published-event listener
  that throws is counted and not retried, for the same reason.
- **Payload compatibility.** Payload readers ignore fields they do not know, so an instance of the
  previous release reads a payload to which a newer release added a field.
- **Known types only.** A worker claims, by poll or by id, only the job types it has a handler for.
  A previous release in a rolling update therefore leaves a job type it does not know to the
  instances that do, instead of failing it after its retries. This holds from this release on.
  **One-time transition:** the release before this one has no filter. During the update to this
  release its pollers claim the new job types and fail each attempt (backoff 10 s, 20 s, 40 s, …,
  five attempts). A new job usually runs on the instance that wrote it right after the commit, before
  any poller sees it; but a job left `PENDING` — its instance stopped, or the hand-over queue was
  full — can be failed by old instances and its notification lost. The window is the update itself;
  operators who cannot accept that can update with old and new instances not overlapping.
- **Retention.** `DONE` rows used to be kept forever, and notifications would make the table grow
  with every comment. The reaper now deletes up to 1000 `DONE` jobs per tick that finished more than
  `qnop.jobs.retention` ago (`QNOP_JOBS_RETENTION`, default seven days), using the partial index
  `ix_job_done_updated_at`. `FAILED` jobs are kept, since they are rare and worth reading.
- **Gone.** The `reviewNotificationExecutor` and `publishedEventExecutor` beans, the
  `qnop.events.sync-dispatch` switch and the `qnop.review.events.dropped` meter. Nothing is dropped
  any more. Account mails of the anti-enumeration flows (#903) keep their own executor: they run
  off the request thread for timing reasons, a lost one is recovered by asking again, and that
  executor drains on shutdown.
