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

import io.qnop.observability.LogContext;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Drives the durable job queue (ADR-0033). A separate bean from {@link JobService} so its calls
 * into the service cross the transactional proxy (claim, run, and failure each get their own
 * transaction). A failing job never stops the worker.
 *
 * <p><strong>One worker per instance (issue #1048).</strong> Every instance polls on a thread of
 * its own, without a cluster-wide lock: instances share the queue through {@code FOR UPDATE SKIP
 * LOCKED}, so adding one adds throughput. The worker claims one job at a time and runs it, up to
 * {@link #MAX_JOBS_PER_TICK} per tick, so no job sits claimed but not started. While a job runs, a
 * second thread extends its lease every quarter of the lease, so the reaper — still under ShedLock,
 * since it is one statement for the whole cluster — reclaims only the jobs of a worker that
 * stopped.
 *
 * <p><strong>Run after commit (issue #1058).</strong> A job enqueued with {@link
 * JobEnqueuer#enqueueAndRunAfterCommit} is claimed by id and run on one of {@link
 * #AFTER_COMMIT_THREADS} further threads as soon as its transaction commits, under the same lease
 * and bookkeeping; the heartbeat covers every job this instance runs.
 */
@Component
public class JobQueuePoller {

  private static final Logger log = LoggerFactory.getLogger(JobQueuePoller.class);

  /** How many jobs one tick runs at most before it waits for the next. */
  static final int MAX_JOBS_PER_TICK = 20;

  private static final Duration STOP_WAIT = Duration.ofSeconds(30);

  /** Threads that run jobs right after their commit (issue #1058). */
  static final int AFTER_COMMIT_THREADS = 2;

  /**
   * Jobs waiting for an after-commit thread. A full queue costs nothing but latency: the job is
   * already committed, and the poller runs what the after-commit path did not take.
   */
  static final int AFTER_COMMIT_QUEUE = 200;

  private final JobService jobService;
  private final Duration pollInterval;
  private final Duration retention;
  private final boolean runAfterCommitInline;
  private final Set<UUID> running = ConcurrentHashMap.newKeySet();
  private volatile boolean stopping;
  private ScheduledExecutorService worker;
  private ScheduledExecutorService leases;
  private volatile ThreadPoolExecutor afterCommit;

  /**
   * @param runAfterCommitInline makes the committing thread wait for its after-commit jobs instead
   *     of handing them over; integration tests set it so they can assert right after a request
   */
  @Autowired
  public JobQueuePoller(
      JobService jobService,
      @Value("${qnop.jobs.poll-interval-ms:5000}") long pollIntervalMs,
      @Value("${qnop.jobs.retention:P7D}") Duration retention,
      @Value("${qnop.jobs.sync-dispatch:false}") boolean runAfterCommitInline) {
    if (retention.isNegative() || retention.isZero()) {
      throw new IllegalArgumentException("qnop.jobs.retention must be positive: " + retention);
    }
    this.jobService = jobService;
    this.pollInterval = Duration.ofMillis(pollIntervalMs);
    this.retention = retention;
    this.runAfterCommitInline = runAfterCommitInline;
  }

  /** With the defaults, for tests. */
  JobQueuePoller(JobService jobService, long pollIntervalMs) {
    this(jobService, pollIntervalMs, Duration.ofDays(7), false);
  }

  /** Starts this instance's worker and lease heartbeat once the application is up. */
  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (worker != null) {
      return;
    }
    stopping = false;
    long pollMillis = pollInterval.toMillis();
    worker = Executors.newSingleThreadScheduledExecutor(daemon("qnop-job-worker"));
    worker.scheduleWithFixedDelay(this::pollSafely, pollMillis, pollMillis, TimeUnit.MILLISECONDS);
    long beatMillis = jobService.lease().toMillis() / 4;
    leases = Executors.newSingleThreadScheduledExecutor(daemon("qnop-job-lease"));
    leases.scheduleWithFixedDelay(
        this::heartbeatSafely, beatMillis, beatMillis, TimeUnit.MILLISECONDS);
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            AFTER_COMMIT_THREADS,
            AFTER_COMMIT_THREADS,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(AFTER_COMMIT_QUEUE),
            daemon("qnop-job-after-commit"),
            (task, executor) ->
                log.debug("After-commit job queue full; the poller runs the job instead"));
    pool.allowCoreThreadTimeOut(true);
    afterCommit = pool;
  }

  /**
   * Runs a job right after the transaction that enqueued it commits (issue #1058), so a
   * notification goes out as soon as the action that caused it is saved rather than on the next
   * poll. {@code fallbackExecution}: enqueued outside a transaction, the job is committed already.
   * Before the application is ready, while it stops, or with the hand-over queue full, nothing
   * happens here and the poller of some instance runs the job.
   */
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
  public void onEnqueued(JobEnqueued event) {
    if (stopping) {
      return;
    }
    if (runAfterCommitInline) {
      runAndWait(event.jobId());
      return;
    }
    ThreadPoolExecutor pool = afterCommit;
    if (pool != null) {
      try {
        pool.execute(() -> runIfClaimable(event.jobId()));
      } catch (RuntimeException rejected) {
        // Shut down between the check and the hand-over; the poller has it.
        log.debug("After-commit job {} left to the poller: {}", event.jobId(), rejected.toString());
      }
    }
  }

  /**
   * The inline variant for tests, still on a thread of its own: this listener runs while the
   * committed transaction's resources are bound to the calling thread, so a {@code REQUIRED}
   * transaction opened here would join that finished one and its writes would never commit.
   */
  private void runAndWait(UUID id) {
    Thread thread = new Thread(() -> runIfClaimable(id), "qnop-job-after-commit-inline");
    thread.start();
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** Claims and runs one specific job, unless another worker has it or this instance stops. */
  void runIfClaimable(UUID id) {
    if (stopping) {
      return;
    }
    try {
      if (!jobService.claim(id)) {
        return;
      }
    } catch (RuntimeException e) {
      log.warn("Could not claim job {} after its commit; the poller runs it: {}", id, e.toString());
      return;
    }
    run(id);
  }

  /**
   * Stops claiming as soon as the context starts to close — before the web server drains — so no
   * new job starts during shutdown.
   */
  @EventListener(ContextClosedEvent.class)
  public void stopClaiming() {
    stopping = true;
  }

  /**
   * Stops claiming, lets a running job finish for a bounded time, and keeps its lease alive while
   * it does. A job still running after that is not interrupted and not failed: it is left to its
   * lease, and the reaper hands it to another instance once the lease has run out.
   */
  @PreDestroy
  public synchronized void stop() {
    stopping = true;
    ThreadPoolExecutor pool = afterCommit;
    if (pool != null) {
      // Queued hand-overs see `stopping` and return; those jobs stay PENDING for the poller.
      pool.shutdown();
    }
    // One budget for both, so stopping never takes longer than STOP_WAIT plus the lease thread.
    long deadline = System.nanoTime() + STOP_WAIT.toNanos();
    if (worker != null) {
      worker.shutdown(); // no interrupt: an interrupted handler would record a bogus failure
      awaitQuietly(worker, remaining(deadline));
      worker = null;
    }
    if (pool != null) {
      awaitQuietly(pool, remaining(deadline));
      afterCommit = null;
    }
    if (leases != null) {
      leases.shutdownNow();
      awaitQuietly(leases, Duration.ofSeconds(5));
      leases = null;
    }
  }

  /**
   * Claims due jobs one at a time and runs each, until nothing is due, the tick's limit is reached
   * or the instance is stopping. A handler failure is recorded (retry/backoff) and the next job
   * runs.
   */
  public void poll() {
    for (int ran = 0; ran < MAX_JOBS_PER_TICK && !stopping; ran++) {
      Optional<UUID> claimed = jobService.claimNext();
      if (claimed.isEmpty()) {
        return; // the common tick: say nothing rather than a line every five seconds
      }
      run(claimed.get());
    }
  }

  private void run(UUID id) {
    // Async work has no request behind it, so without this the whole extraction
    // and re-anchoring cascade would log unattributed (issue #659). The scope
    // closes before the next job, so one job's id can never label another's.
    running.add(id);
    try (LogContext.Scope ignored = LogContext.scope(LogContext.JOB_ID, id)) {
      try {
        jobService.runOne(id);
      } catch (RuntimeException e) {
        // The queue's own retry/backoff decides what happens next; this is the
        // line that says a job attempt went wrong at all.
        if (stopping) {
          // Most likely the shutdown pulled the database away under the handler; that is not
          // the job's fault. Its lease runs out and another instance runs it.
          log.info(
              "Job {} stopped with the instance; it is left to its lease: {}", id, e.toString());
          return;
        }
        log.warn("Job {} failed and will be retried or failed by the queue", id, e);
        try {
          jobService.recordFailure(id, e);
        } catch (OptimisticLockingFailureException reaped) {
          // The reaper took the job back between the failure and its bookkeeping (#1048).
          log.info("Job {} failed after its lease was lost; the attempt is not recorded", id);
        } catch (RuntimeException recordError) {
          log.error("Could not record failure for job {}", id, recordError);
        }
      }
    } finally {
      running.remove(id);
    }
  }

  /** Extends the lease of every job this instance is running. */
  void heartbeat() {
    for (UUID id : running) {
      try {
        // Re-check: the job may have finished between reading it and the update.
        if (!jobService.heartbeat(id) && running.contains(id)) {
          log.warn("Lost the lease of running job {}; another instance may run it again", id);
        }
      } catch (RuntimeException e) {
        // One job's failed renewal must not cost the others theirs this round.
        log.warn("Could not extend the lease of running job {}: {}", id, e.toString());
      }
    }
  }

  /**
   * Reclaims jobs whose worker stopped extending their lease, and deletes one batch of jobs that
   * finished longer than {@code qnop.jobs.retention} ago (issue #1058).
   */
  @Scheduled(
      fixedDelayString = "${qnop.jobs.reaper-interval-ms:60000}",
      initialDelayString = "${qnop.jobs.reaper-interval-ms:60000}")
  @SchedulerLock(name = "jobQueueReaper", lockAtMostFor = "PT2M")
  public void reap() {
    int reclaimed = jobService.reapStale();
    if (reclaimed > 0) {
      log.warn("Reaped {} RUNNING job(s) with an expired lease back to PENDING", reclaimed);
    }
    int purged = jobService.purgeDone(retention);
    if (purged > 0) {
      log.debug("Deleted {} job(s) finished more than {} ago", purged, retention);
    }
  }

  private void pollSafely() {
    try {
      poll();
    } catch (Throwable e) {
      // Throwable: anything escaping here would end the scheduled polling for good.
      log.warn("Job queue poll failed; trying again in {}: {}", pollInterval, e.toString());
    }
  }

  private void heartbeatSafely() {
    try {
      heartbeat();
    } catch (Throwable e) {
      log.warn("Could not extend the lease of the running job: {}", e.toString());
    }
  }

  private static ThreadFactory daemon(String name) {
    return runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  private static Duration remaining(long deadlineNanos) {
    return Duration.ofNanos(Math.max(0, deadlineNanos - System.nanoTime()));
  }

  private static void awaitQuietly(ExecutorService executor, Duration wait) {
    try {
      executor.awaitTermination(wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
