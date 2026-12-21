/*
 * Copyright (c) 2026-present devtank42 GmbH
 *
 * This file is part of qnop (Qualified Notes on Papers).
 *
 * qnop is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * qnop is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with qnop. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.qnop.service.job;

import io.qnop.entity.Job;
import io.qnop.entity.JobStatus;
import io.qnop.observability.LogContext;
import io.qnop.observability.metrics.AfterCommit;
import io.qnop.observability.metrics.JobMeters;
import io.qnop.repository.JobRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The durable async job queue (issue #242, ADR-0033). {@link #enqueue} writes a job in the caller's
 * transaction (outbox); {@link JobQueuePoller} then drives execution by calling {@link #claimNext},
 * {@link #runOne} and {@link #recordFailure} — kept as separate transactional units (not
 * self-invoked) so a handler failure rolls back its own effects without losing the failure
 * bookkeep, and so {@link #reapStale} can recover jobs stranded {@code RUNNING} by a crash.
 * Handlers are dispatched by {@code Job.type} and must be idempotent.
 *
 * <p><strong>Handler transactions (issue #314).</strong> {@link #runOne} deliberately runs the
 * handler <em>without</em> an ambient transaction, so a handler doing slow I/O (an S3 fetch, a PDF
 * parse) never pins a pooled DB connection for its whole duration. Each handler owns the
 * transaction around its own writes, and the terminal {@code DONE} write is a separate short
 * transaction. Handler-effects and {@code DONE} are therefore no longer one atomic unit — the
 * mandatory idempotency (a re-run after a crash between the two is a no-op) is what keeps this
 * safe.
 *
 * <p><strong>Workers and leases (issue #1048).</strong> Every instance runs its own worker, named
 * by {@link #workerId()}. It claims one job at a time; the claim records the worker as the job's
 * owner and starts its lease, which the worker's heartbeat extends while the handler runs. The
 * reaper reclaims a job only once its lease has run out — a worker that stopped — and a worker that
 * lost its lease writes neither {@code DONE} nor a failure over the instance that now runs the job.
 */
@Service
public class JobService {

  private static final Logger log = LoggerFactory.getLogger(JobService.class);

  static final Duration BACKOFF_BASE = Duration.ofSeconds(10);
  static final Duration BACKOFF_CAP = Duration.ofMinutes(10);
  private static final int MAX_ERROR_LENGTH = 2000;

  /**
   * The shortest lease accepted. The heartbeat runs every quarter of it and may wait for a pooled
   * connection (up to 30 s by default), so a shorter lease could expire while its worker is alive.
   */
  static final Duration MIN_LEASE = Duration.ofMinutes(1);

  private final JobRepository repository;
  private final JobEnqueuer enqueuer;
  private final Map<String, JobHandler> handlers;
  private final JobMeters meters;
  private final Duration lease;
  private final String workerId;

  @Autowired
  public JobService(
      JobRepository repository,
      JobEnqueuer enqueuer,
      List<JobHandler> handlers,
      JobMeters meters,
      @Value("${qnop.jobs.lease:PT2M}") Duration lease) {
    this(repository, enqueuer, handlers, meters, lease, WorkerIds.forThisInstance());
  }

  /** With a fixed worker name, for tests. */
  JobService(
      JobRepository repository,
      JobEnqueuer enqueuer,
      List<JobHandler> handlers,
      JobMeters meters,
      Duration lease,
      String workerId) {
    if (lease.compareTo(MIN_LEASE) < 0) {
      throw new IllegalArgumentException(
          "qnop.jobs.lease must be at least " + MIN_LEASE + ": " + lease);
    }
    this.repository = repository;
    this.enqueuer = enqueuer;
    this.meters = meters;
    this.lease = lease;
    this.workerId = workerId;
    this.handlers =
        handlers.stream()
            .collect(Collectors.toUnmodifiableMap(JobHandler::type, Function.identity()));
    // Each handler's retry and failure series exist from the start (issue #984).
    this.handlers.keySet().forEach(meters::typeDeclared);
  }

  /**
   * Enqueues a job to run as soon as the poller picks it up. Delegates to {@link JobEnqueuer} — the
   * narrow write-side bean handlers depend on to avoid the dispatch↔handler cycle (issue #318) —
   * while remaining the queue's public facade for callers that already hold a {@code JobService}.
   * Runs in the caller's transaction (outbox): the job and the triggering write commit together.
   */
  public UUID enqueue(String type, String payload) {
    return enqueuer.enqueue(type, payload);
  }

  /** The name this instance's worker records as the owner of the jobs it claims. */
  public String workerId() {
    return workerId;
  }

  /** How long a claimed job stays this worker's without a heartbeat. */
  public Duration lease() {
    return lease;
  }

  /**
   * Claims the next due job for this instance's worker, or empty when nothing is due. Only job
   * types this instance has a handler for are claimed (issue #1058).
   */
  @Transactional
  public Optional<UUID> claimNext() {
    return repository.claimNext(workerId, handlers.keySet());
  }

  /**
   * Claims one specific job if it is still pending and due, for the run-after-commit path (issue
   * #1058). False when another worker already has it, or when this instance has no handler for it.
   */
  public boolean claim(UUID id) {
    return repository.claim(id, workerId, handlers.keySet());
  }

  /**
   * Extends the lease of a job this worker is running. Returns false when the lease is already lost
   * (the job was reaped, perhaps claimed elsewhere); the caller can only log that, the handler
   * keeps running and its completion is not written.
   */
  public boolean heartbeat(UUID id) {
    return repository.heartbeat(id, workerId);
  }

  /**
   * Runs one claimed job: dispatches its handler, then marks it {@code DONE}. Intentionally
   * <em>not</em> {@code @Transactional} (issue #314) — the handler must be free to do slow I/O
   * without holding a DB connection, so it owns the transaction around its own writes and this
   * method marks {@code DONE} in a separate short transaction (via the repository). A throwing
   * handler propagates to the caller, which records the failure; the {@code RUNNING} guard plus
   * handler idempotency make a re-run a no-op.
   */
  public void runOne(UUID id) {
    Job job = repository.findById(id).orElse(null);
    if (job == null || !ownedByThisWorker(job)) {
      return;
    }
    JobHandler handler = handlers.get(job.getType());
    if (handler == null) {
      throw new IllegalStateException("No JobHandler registered for type: " + job.getType());
    }
    // The type belongs on every line the handler writes: an id alone says which
    // job, not what it was trying to do (issue #659).
    try (LogContext.Scope ignored = LogContext.scope(LogContext.JOB_TYPE, job.getType())) {
      meters.waited(job.getType(), Duration.between(job.getRunAfter(), Instant.now()));
      long startedAt = System.nanoTime();
      try {
        handler.handle(job.getPayload());
      } catch (RuntimeException e) {
        // The same test recordFailure applies next, so the outcome here says what
        // the queue is about to do with the job: try again, or give up.
        boolean exhausted = job.getAttempts() >= job.getMaxAttempts();
        meters.executed(
            job.getType(),
            exhausted ? JobMeters.Outcome.FAILED : JobMeters.Outcome.RETRY,
            Duration.ofNanos(System.nanoTime() - startedAt));
        throw e;
      }
      Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
      if (!repository.completeIfOwned(id, workerId)) {
        // The lease ran out while the handler ran; the job is queued again or already runs on
        // another instance. Handlers are idempotent, so the re-run is safe — but say so: a
        // handler that outlives the lease needs a longer one.
        log.warn(
            "Job finished after {} ms but its lease was lost; it was queued again or already runs"
                + " elsewhere",
            elapsed.toMillis());
        return;
      }
      meters.executed(job.getType(), JobMeters.Outcome.SUCCESS, elapsed);
      // One line per completed job, with the duration: the cheapest way to see a
      // handler that has quietly become slow.
      log.info("Job done in {} ms", elapsed.toMillis());
    }
  }

  /**
   * Records a failed attempt in its own transaction: retry with backoff while attempts remain, else
   * {@code FAILED}.
   */
  @Transactional
  public void recordFailure(UUID id, Throwable cause) {
    Job job = repository.findById(id).orElse(null);
    if (job == null || !ownedByThisWorker(job)) {
      return; // reaped meanwhile: the attempt belongs to whoever holds the job now
    }
    String error = errorText(cause);
    if (job.getAttempts() >= job.getMaxAttempts()) {
      log.warn(
          "Job {} ({}) failed permanently after {} attempts", id, job.getType(), job.getAttempts());
      job.markFailed(error);
    } else {
      Instant next = Instant.now().plus(backoff(job.getAttempts()));
      log.info(
          "Job {} ({}) attempt {} failed; retrying at {}",
          id,
          job.getType(),
          job.getAttempts(),
          next);
      job.scheduleRetry(next, error);
    }
    repository.save(job);
  }

  /**
   * Reclaims {@code RUNNING} jobs whose lease ran out (a worker that crashed or stopped
   * heartbeating) back to {@code PENDING}.
   */
  @Transactional
  public int reapStale() {
    int reclaimed = repository.reapExpiredLeases(lease.toSeconds());
    if (reclaimed > 0) {
      AfterCommit.run(() -> meters.reaped(reclaimed));
    }
    return reclaimed;
  }

  /** How many finished jobs one purge deletes at most; the next reaper tick takes the rest. */
  static final int PURGE_BATCH = 1000;

  /**
   * Deletes {@code DONE} jobs older than {@code retention} (issue #1058), one bounded batch per
   * call. Returns how many were deleted.
   */
  @Transactional
  public int purgeDone(Duration retention) {
    return repository.purgeDone(retention.toSeconds(), PURGE_BATCH);
  }

  /**
   * A queue-depth snapshot for observability (issue #348): the backlog ({@code pending}), the
   * in-flight count ({@code running}), how many of those are stranded past the stale threshold
   * ({@code staleRunning} — a dead worker or a wedged poller/reaper), and the terminal failures
   * ({@code failed}). Returned as primitives so the web/actuator layer never touches the entity
   * enum.
   */
  public record QueueStats(long pending, long running, long staleRunning, long failed) {}

  /** The current queue-depth snapshot (issue #348), reusing the reaper's lease. */
  @Transactional(readOnly = true)
  public QueueStats queueStats() {
    return new QueueStats(
        repository.countByStatus(JobStatus.PENDING),
        repository.countByStatus(JobStatus.RUNNING),
        // Exactly what the reaper would take back now, on the database clock.
        repository.countExpiredLeases(lease.toSeconds()),
        repository.countByStatus(JobStatus.FAILED));
  }

  /**
   * How long the longest-waiting due job has been waiting (issue #962), zero when nothing is due. A
   * queue can be short and still stuck; this is the number that says whether it is moving.
   */
  @Transactional(readOnly = true)
  public Duration oldestPendingAge() {
    Instant now = Instant.now();
    Instant earliest = repository.findEarliestRunAfter(JobStatus.PENDING, now);
    return earliest == null ? Duration.ZERO : Duration.between(earliest, now);
  }

  private boolean ownedByThisWorker(Job job) {
    return job.getStatus() == JobStatus.RUNNING && workerId.equals(job.getLockedBy());
  }

  /** Capped exponential backoff: {@code base * 2^(attempts-1)}, clamped to the cap. */
  static Duration backoff(int attempts) {
    int shift = Math.min(Math.max(attempts - 1, 0), 20);
    long seconds = BACKOFF_BASE.getSeconds() << shift;
    return Duration.ofSeconds(Math.min(seconds, BACKOFF_CAP.getSeconds()));
  }

  private static String errorText(Throwable cause) {
    String text = cause.getClass().getName() + ": " + cause.getMessage();
    return text.length() > MAX_ERROR_LENGTH ? text.substring(0, MAX_ERROR_LENGTH) : text;
  }
}
