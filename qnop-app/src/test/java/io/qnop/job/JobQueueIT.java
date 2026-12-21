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
package io.qnop.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.qnop.bootstrap.AbstractIntegrationTest;
import io.qnop.entity.Job;
import io.qnop.entity.JobStatus;
import io.qnop.repository.JobRepository;
import io.qnop.service.job.JobEnqueuer;
import io.qnop.service.job.JobHandler;
import io.qnop.service.job.JobQueuePoller;
import io.qnop.service.job.JobService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** End-to-end tests for the durable async job queue (issue #242, ADR-0033). Requires Docker. */
@Import(JobQueueIT.TestHandlerConfig.class)
class JobQueueIT extends AbstractIntegrationTest {

  static final String TYPE = "test.job";

  @Autowired private JobService jobService;
  @Autowired private JobEnqueuer jobEnqueuer;
  @Autowired private JobQueuePoller poller;
  @Autowired private JobRepository jobRepository;
  @Autowired private TestJobHandler handler;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager txManager;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM job");
    handler.reset();
  }

  @Test
  @DisplayName("the oldest pending age counts due jobs only, and is zero for an idle queue (#962)")
  void oldestPendingAgeCountsDueJobsOnly() {
    assertThat(jobService.oldestPendingAge()).isEqualTo(Duration.ZERO);

    UUID retryLater = jobService.enqueue(TYPE, "{}");
    jdbc.update("UPDATE job SET run_after = now() + interval '1 hour' WHERE id = ?", retryLater);
    // A retry scheduled for later is not waiting yet.
    assertThat(jobService.oldestPendingAge()).isEqualTo(Duration.ZERO);

    UUID overdue = jobService.enqueue(TYPE, "{}");
    jdbc.update("UPDATE job SET run_after = now() - interval '10 minutes' WHERE id = ?", overdue);
    UUID lessOverdue = jobService.enqueue(TYPE, "{}");
    jdbc.update(
        "UPDATE job SET run_after = now() - interval '2 minutes' WHERE id = ?", lessOverdue);

    assertThat(jobService.oldestPendingAge())
        .isBetween(Duration.ofMinutes(10), Duration.ofMinutes(11));
  }

  @Test
  @DisplayName("an enqueued job is claimed, handled, and marked DONE")
  void enqueuedJobRunsToDone() {
    UUID id = jobService.enqueue(TYPE, "{\"k\":\"v\"}");

    poller.poll();

    assertThat(handler.invocations.get()).isEqualTo(1);
    assertThat(jobRepository.findById(id).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  @DisplayName("a failing handler is retried with backoff, then succeeds")
  void handlerFailureRetriesThenSucceeds() {
    handler.failFirstN = 1; // fail the first attempt only
    UUID id = jobService.enqueue(TYPE, "{}");

    poller.poll(); // attempt 1 fails → scheduled retry

    Job afterFail = jobRepository.findById(id).orElseThrow();
    assertThat(afterFail.getStatus()).isEqualTo(JobStatus.PENDING);
    assertThat(afterFail.getAttempts()).isEqualTo(1);
    assertThat(afterFail.getRunAfter()).isAfter(Instant.now()); // backoff pushed it forward
    assertThat(afterFail.getLastError()).contains("boom");

    makeDue(id);
    poller.poll(); // attempt 2 succeeds

    Job afterSuccess = jobRepository.findById(id).orElseThrow();
    assertThat(afterSuccess.getStatus()).isEqualTo(JobStatus.DONE);
    assertThat(afterSuccess.getAttempts()).isEqualTo(2);
    assertThat(handler.invocations.get()).isEqualTo(2);
  }

  @Test
  @DisplayName("a job that never succeeds is marked FAILED once attempts are exhausted")
  void exhaustsRetriesAndFails() {
    handler.failFirstN = 99; // always fail
    UUID id = insertPendingJob(1); // max_attempts = 1 → one failure exhausts it

    poller.poll();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(job.getAttempts()).isEqualTo(1);
    assertThat(job.getLastError()).isNotNull();
  }

  @Test
  @DisplayName("the reaper returns crash-stranded RUNNING jobs to PENDING")
  void reaperReclaimsStaleRunning() {
    UUID id = insertRunningJob(Instant.now().minus(10, ChronoUnit.MINUTES));

    poller.reap();

    assertThat(jobRepository.findById(id).orElseThrow().getStatus()).isEqualTo(JobStatus.PENDING);
  }

  @Test
  @DisplayName("a claim records this instance as the owner and bumps the row version (#1048)")
  void aClaimRecordsTheOwner() {
    UUID id = jobService.enqueue(TYPE, "{}");
    long before = jdbc.queryForObject("SELECT version FROM job WHERE id = ?", Long.class, id);

    UUID claimed = jobService.claimNext().orElseThrow();

    assertThat(claimed).isEqualTo(id);
    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getLockedBy()).isEqualTo(jobService.workerId());
    assertThat(jdbc.queryForObject("SELECT version FROM job WHERE id = ?", Long.class, id))
        .isGreaterThan(before);
  }

  @Test
  @DisplayName("a job whose worker keeps heartbeating is not reaped, however long it runs")
  void aHeartbeatKeepsTheLease() {
    UUID id = jobService.enqueue(TYPE, "{}");
    jobService.claimNext().orElseThrow();
    // The job has run for ten minutes — twice the old fixed stale threshold.
    jdbc.update("UPDATE job SET updated_at = now() - interval '10 minutes' WHERE id = ?", id);

    assertThat(jobService.heartbeat(id)).isTrue();
    poller.reap();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getLockedBy()).isEqualTo(jobService.workerId());
  }

  @Test
  @DisplayName("an expired lease is reaped: back to PENDING with no owner, and no heartbeat after")
  void anExpiredLeaseIsReaped() {
    UUID id = jobService.enqueue(TYPE, "{}");
    jobService.claimNext().orElseThrow();
    jdbc.update("UPDATE job SET updated_at = now() - interval '10 minutes' WHERE id = ?", id);

    poller.reap();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.PENDING);
    assertThat(job.getLockedBy()).isNull();
    assertThat(jobService.heartbeat(id)).as("the lease is gone").isFalse();
  }

  @Test
  @DisplayName("a job whose worker died on its last attempt is failed, not reaped forever")
  void anExhaustedExpiredJobFails() {
    UUID id = insertRunningJob(Instant.now().minus(10, ChronoUnit.MINUTES));
    jdbc.update("UPDATE job SET attempts = max_attempts WHERE id = ?", id);

    poller.reap();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.FAILED);
    assertThat(job.getLastError()).contains("last attempt");
  }

  @Test
  @DisplayName("the stale count is what the reaper would reclaim")
  void staleCountMatchesTheReaper() {
    insertRunningJob(Instant.now().minus(3, ChronoUnit.MINUTES)); // ownerless: not yet
    UUID owned = jobService.enqueue(TYPE, "{}");
    jobService.claimNext().orElseThrow();
    jdbc.update("UPDATE job SET updated_at = now() - interval '3 minutes' WHERE id = ?", owned);

    assertThat(jobService.queueStats().staleRunning()).isEqualTo(1);
    assertThat(jobService.reapStale()).isEqualTo(1);
  }

  @Test
  @DisplayName("a job a previous release claimed (no owner) keeps the old five-minute tolerance")
  void anOwnerlessJobKeepsTheLegacyThreshold() {
    UUID threeMinutes = insertRunningJob(Instant.now().minus(3, ChronoUnit.MINUTES));
    UUID sixMinutes = insertRunningJob(Instant.now().minus(6, ChronoUnit.MINUTES));

    poller.reap();

    assertThat(jobRepository.findById(threeMinutes).orElseThrow().getStatus())
        .isEqualTo(JobStatus.RUNNING);
    assertThat(jobRepository.findById(sixMinutes).orElseThrow().getStatus())
        .isEqualTo(JobStatus.PENDING);
  }

  @Test
  @DisplayName("a worker that lost its lease mid-run does not mark the new owner's job DONE")
  void aLostLeaseDoesNotComplete() {
    UUID id = jobService.enqueue(TYPE, "{}");
    // While the handler runs, the job is reaped and claimed by another instance.
    handler.during = () -> takeOver(id);

    poller.poll();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getLockedBy()).isEqualTo("another-instance");
  }

  @Test
  @DisplayName("a worker that lost its lease mid-run records no failure on the new owner's job")
  void aLostLeaseRecordsNoFailure() {
    UUID id = jobService.enqueue(TYPE, "{}");
    handler.failFirstN = 1;
    handler.during = () -> takeOver(id);

    poller.poll();

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.RUNNING);
    assertThat(job.getLockedBy()).isEqualTo("another-instance");
    assertThat(job.getLastError()).isNull();
  }

  @Test
  @DisplayName("two workers claiming at the same moment get different jobs")
  void concurrentWorkersClaimDifferentJobs() throws Exception {
    UUID first = jobService.enqueue(TYPE, "{}");
    UUID second = jobService.enqueue(TYPE, "{}");
    TransactionTemplate tx = new TransactionTemplate(txManager);
    CountDownLatch aClaimed = new CountDownLatch(1);
    CountDownLatch bDone = new CountDownLatch(1);

    // Worker A claims and keeps its transaction (and row lock) open until B has claimed.
    CompletableFuture<UUID> a =
        CompletableFuture.supplyAsync(
            () ->
                tx.execute(
                    status -> {
                      UUID id = jobRepository.claimNext("worker-a", List.of(TYPE)).orElseThrow();
                      aClaimed.countDown();
                      await(bDone);
                      return id;
                    }));
    await(aClaimed);
    UUID b = tx.execute(status -> jobRepository.claimNext("worker-b", List.of(TYPE)).orElseThrow());
    bDone.countDown();

    assertThat(a.get(30, TimeUnit.SECONDS)).isNotEqualTo(b);
    assertThat(Set.of(a.get(), b)).containsExactlyInAnyOrder(first, second);
  }

  @Test
  @DisplayName("enqueue is transactional with the caller (outbox): a rollback drops the job")
  void enqueueRollsBackWithCaller() {
    TransactionTemplate tx = new TransactionTemplate(txManager);

    assertThatThrownBy(
            () ->
                tx.executeWithoutResult(
                    status -> {
                      jobService.enqueue(TYPE, "{}");
                      throw new IllegalStateException("caller failed after enqueue");
                    }))
        .isInstanceOf(IllegalStateException.class);

    assertThat(jobRepository.count()).isZero();
  }

  @Test
  @DisplayName("re-running an already-DONE job is a no-op (idempotency guard)")
  void runOneIsIdempotentOnDoneJob() {
    UUID id = jobService.enqueue(TYPE, "{}");
    poller.poll();
    assertThat(handler.invocations.get()).isEqualTo(1);

    jobService.runOne(id); // simulate a re-delivery of a completed job

    assertThat(handler.invocations.get()).isEqualTo(1); // not handled twice
    assertThat(jobRepository.findById(id).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  @DisplayName("a worker claims only job types it has a handler for (#1058)")
  void unknownTypesAreLeftAlone() {
    UUID foreign = jobService.enqueue("a.type.from.a.newer.release", "{}");
    UUID known = jobService.enqueue(TYPE, "{}");

    poller.poll();

    assertThat(jobRepository.findById(known).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
    Job untouched = jobRepository.findById(foreign).orElseThrow();
    assertThat(untouched.getStatus()).isEqualTo(JobStatus.PENDING);
    assertThat(untouched.getAttempts()).isZero();
  }

  @Test
  @DisplayName(
      "a job is claimed by id once, only for a known type, whatever the clocks say (#1058)")
  void claimByIdIsExclusive() {
    UUID id = jobService.enqueue(TYPE, "{}");
    // The instance's clock ahead of the database's: run_after lies in the database's future.
    jdbc.update("UPDATE job SET run_after = now() + interval '5 seconds' WHERE id = ?", id);
    UUID foreign = jobService.enqueue("a.type.from.a.newer.release", "{}");

    assertThat(jobService.claim(id)).isTrue();
    assertThat(jobService.claim(id)).isFalse();
    assertThat(jobService.claim(foreign)).isFalse();
    assertThat(jdbc.queryForObject("SELECT locked_by FROM job WHERE id = ?", String.class, id))
        .isEqualTo(jobService.workerId());
  }

  @Test
  @DisplayName("a job enqueued to run after commit has run once the transaction commits (#1058)")
  void runAfterCommitRunsOnCommit() {
    TransactionTemplate tx = new TransactionTemplate(txManager);

    UUID id =
        tx.execute(
            status -> {
              UUID queued = jobEnqueuer.enqueueAndRunAfterCommit(TYPE, "{}");
              assertThat(handler.invocations.get()).isZero(); // not before the commit
              return queued;
            });

    assertThat(handler.invocations.get()).isEqualTo(1);
    assertThat(jobRepository.findById(id).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  @DisplayName("a rolled-back transaction neither keeps nor runs its after-commit job")
  void runAfterCommitRollsBack() {
    TransactionTemplate tx = new TransactionTemplate(txManager);

    assertThatThrownBy(
            () ->
                tx.executeWithoutResult(
                    status -> {
                      jobEnqueuer.enqueueAndRunAfterCommit(TYPE, "{}");
                      throw new IllegalStateException("caller failed after enqueue");
                    }))
        .isInstanceOf(IllegalStateException.class);

    assertThat(handler.invocations.get()).isZero();
    assertThat(jobRepository.count()).isZero();
  }

  @Test
  @DisplayName("an after-commit job that fails is retried by the queue like any other")
  void runAfterCommitFailureIsRetried() {
    handler.failFirstN = 1;

    UUID id = jobEnqueuer.enqueueAndRunAfterCommit(TYPE, "{}");

    Job job = jobRepository.findById(id).orElseThrow();
    assertThat(job.getStatus()).isEqualTo(JobStatus.PENDING);
    assertThat(job.getAttempts()).isEqualTo(1);
    makeDue(id);
    poller.poll();
    assertThat(jobRepository.findById(id).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
  }

  @Test
  @DisplayName("the reaper deletes finished jobs past the retention and keeps everything else")
  void finishedJobsArePurged() {
    UUID oldDone = jobService.enqueue(TYPE, "{}");
    UUID freshDone = jobService.enqueue(TYPE, "{}");
    poller.poll();
    UUID oldFailed = jobService.enqueue(TYPE, "{}");
    UUID oldPending = jobService.enqueue(TYPE, "{}");
    jdbc.update("UPDATE job SET status = 'FAILED' WHERE id = ?", oldFailed);
    jdbc.update(
        "UPDATE job SET updated_at = now() - interval '8 days' WHERE id IN (?, ?, ?)",
        oldDone,
        oldFailed,
        oldPending);
    jdbc.update("UPDATE job SET run_after = now() + interval '1 hour' WHERE id = ?", oldPending);

    poller.reap();

    assertThat(jobRepository.findById(oldDone)).isEmpty();
    assertThat(jobRepository.findById(freshDone)).isPresent();
    assertThat(jobRepository.findById(oldFailed)).isPresent();
    assertThat(jobRepository.findById(oldPending)).isPresent();
  }

  private void makeDue(UUID id) {
    jdbc.update(
        "UPDATE job SET run_after = ? WHERE id = ?::uuid",
        Timestamp.from(Instant.now().minusSeconds(1)),
        id.toString());
  }

  private UUID insertPendingJob(int maxAttempts) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO job (id, type, payload, status, attempts, max_attempts, run_after,"
            + " created_at, updated_at, version)"
            + " VALUES (?::uuid, ?, ?::jsonb, 'PENDING', 0, ?, now(), now(), now(), 0)",
        id.toString(),
        TYPE,
        "{}",
        maxAttempts);
    return id;
  }

  /** Another instance's reaper and worker taking the job over: owner changes, version moves on. */
  private void takeOver(UUID id) {
    jdbc.update(
        "UPDATE job SET locked_by = 'another-instance', version = version + 1 WHERE id = ?", id);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(30, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for the other worker");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private UUID insertRunningJob(Instant updatedAt) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO job (id, type, payload, status, attempts, max_attempts, run_after,"
            + " created_at, updated_at, version)"
            + " VALUES (?::uuid, ?, ?::jsonb, 'RUNNING', 1, 5, now(), now(), ?, 0)",
        id.toString(),
        TYPE,
        "{}",
        Timestamp.from(updatedAt));
    return id;
  }

  /** A handler whose failure behaviour and invocation count the tests control. */
  static class TestJobHandler implements JobHandler {
    final AtomicInteger invocations = new AtomicInteger();
    volatile int failFirstN = 0;
    volatile Runnable during = () -> {};

    @Override
    public String type() {
      return TYPE;
    }

    @Override
    public void handle(String payload) {
      int n = invocations.incrementAndGet();
      during.run();
      if (n <= failFirstN) {
        throw new IllegalStateException("boom on attempt " + n);
      }
    }

    void reset() {
      invocations.set(0);
      failFirstN = 0;
      during = () -> {};
    }
  }

  @TestConfiguration
  static class TestHandlerConfig {
    @Bean
    TestJobHandler testJobHandler() {
      return new TestJobHandler();
    }
  }
}
