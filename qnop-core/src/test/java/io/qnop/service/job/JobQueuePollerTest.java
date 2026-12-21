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

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the per-instance job worker (issues #349, #1048). {@link JobQueuePoller}'s only
 * collaborator is {@link JobService}, so a mock fully isolates the worker loop: claim one job at a
 * time and run it, record a handler failure and go on, stop at the tick's limit, and keep the
 * running job's lease alive. The transactional and lease semantics against PostgreSQL are covered
 * by {@code JobQueueIT}.
 */
@ExtendWith(MockitoExtension.class)
class JobQueuePollerTest {

  @Mock private JobService jobService;

  private JobQueuePoller poller;

  @BeforeEach
  void setUp() {
    poller = new JobQueuePoller(jobService, 5000);
  }

  @Test
  @DisplayName("poll claims and runs one job at a time until nothing is due")
  void runsEveryClaimedJobInOrder() {
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    when(jobService.claimNext()).thenReturn(Optional.of(a), Optional.of(b), Optional.empty());

    poller.poll();

    InOrder inOrder = Mockito.inOrder(jobService);
    inOrder.verify(jobService).claimNext();
    inOrder.verify(jobService).runOne(a);
    inOrder.verify(jobService).claimNext();
    inOrder.verify(jobService).runOne(b);
    inOrder.verify(jobService).claimNext();
    verify(jobService, never()).recordFailure(any(), any());
  }

  @Test
  @DisplayName("a failing job is recorded and the worker goes on")
  void aFailingJobIsRecordedAndTheWorkerGoesOn() {
    UUID boom = UUID.randomUUID();
    UUID next = UUID.randomUUID();
    when(jobService.claimNext()).thenReturn(Optional.of(boom), Optional.of(next), Optional.empty());
    doThrow(new IllegalStateException("handler blew up")).when(jobService).runOne(boom);

    poller.poll();

    verify(jobService).recordFailure(eq(boom), any());
    verify(jobService).runOne(next);
  }

  @Test
  @DisplayName("a failure to record the failure is swallowed, not propagated")
  void aFailureToRecordIsSwallowed() {
    UUID boom = UUID.randomUUID();
    UUID next = UUID.randomUUID();
    when(jobService.claimNext()).thenReturn(Optional.of(boom), Optional.of(next), Optional.empty());
    doThrow(new IllegalStateException("handler blew up")).when(jobService).runOne(boom);
    doThrow(new IllegalStateException("could not record"))
        .when(jobService)
        .recordFailure(eq(boom), any());

    assertThatCode(() -> poller.poll()).doesNotThrowAnyException();
    verify(jobService).runOne(next);
  }

  @Test
  @DisplayName("one tick runs at most its limit, so a long backlog cannot starve the stop check")
  void stopsAtTheTickLimit() {
    when(jobService.claimNext()).thenAnswer(inv -> Optional.of(UUID.randomUUID()));

    poller.poll();

    verify(jobService, times(JobQueuePoller.MAX_JOBS_PER_TICK)).runOne(any());
  }

  @Test
  @DisplayName("nothing due runs nothing")
  void nothingDueRunsNothing() {
    when(jobService.claimNext()).thenReturn(Optional.empty());

    poller.poll();

    verify(jobService, never()).runOne(any());
  }

  @Test
  @DisplayName("the heartbeat extends the lease of the running job, and only while one runs")
  void heartbeatTargetsTheRunningJob() {
    UUID id = UUID.randomUUID();
    when(jobService.claimNext()).thenReturn(Optional.of(id), Optional.empty());
    when(jobService.heartbeat(id)).thenReturn(true);
    Mockito.doAnswer(
            inv -> {
              poller.heartbeat(); // while the handler runs
              return null;
            })
        .when(jobService)
        .runOne(id);

    poller.poll();
    poller.heartbeat(); // after the job: nothing to extend

    verify(jobService, times(1)).heartbeat(id);
  }

  @Test
  @DisplayName("a job that fails while the instance stops is left to its lease, not failed")
  void aFailureDuringShutdownIsNotRecorded() {
    UUID id = UUID.randomUUID();
    when(jobService.claimNext()).thenReturn(Optional.of(id));
    doAnswer(
            inv -> {
              poller.stopClaiming(); // the context starts to close while the handler runs
              throw new IllegalStateException("EntityManagerFactory is closed");
            })
        .when(jobService)
        .runOne(id);

    poller.poll();

    verify(jobService, never()).recordFailure(any(), any());
    verify(jobService, times(1)).claimNext();
  }

  @Test
  @DisplayName("a stopped worker claims nothing more")
  void aStoppedWorkerClaimsNothing() {
    poller.stop();

    poller.poll();

    verify(jobService, never()).claimNext();
  }

  @Test
  @DisplayName("reap delegates to reapStale and tolerates a positive count")
  void reapDelegatesToReapStale() {
    when(jobService.reapStale()).thenReturn(3);

    assertThatCode(() -> poller.reap()).doesNotThrowAnyException();

    verify(jobService).reapStale();
  }

  @Test
  @DisplayName("the reaper also deletes one batch of finished jobs past the retention (#1058)")
  void reapPurgesFinishedJobs() {
    new JobQueuePoller(jobService, 5000, Duration.ofDays(3), false).reap();

    verify(jobService).purgeDone(Duration.ofDays(3));
  }

  @Test
  @DisplayName("a retention that is not positive is refused at startup")
  void retentionMustBePositive() {
    assertThatThrownBy(() -> new JobQueuePoller(jobService, 5000, Duration.ZERO, false))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("qnop.jobs.retention");
  }

  @Test
  @DisplayName("a job enqueued to run after commit is claimed by id and run (#1058)")
  void afterCommitRunsTheClaimedJob() {
    UUID id = UUID.randomUUID();
    when(jobService.claim(id)).thenReturn(true);

    new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true).onEnqueued(new JobEnqueued(id));

    verify(jobService).runOne(id);
  }

  @Test
  @DisplayName("a job another worker claimed first is not run again after commit")
  void afterCommitLeavesAClaimedJobAlone() {
    UUID id = UUID.randomUUID();
    when(jobService.claim(id)).thenReturn(false);

    new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true).onEnqueued(new JobEnqueued(id));

    verify(jobService, never()).runOne(any());
  }

  @Test
  @DisplayName("a failing after-commit job is recorded like any other")
  void afterCommitFailureIsRecorded() {
    UUID id = UUID.randomUUID();
    when(jobService.claim(id)).thenReturn(true);
    RuntimeException boom = new IllegalStateException("smtp down");
    Mockito.doThrow(boom).when(jobService).runOne(id);

    new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true).onEnqueued(new JobEnqueued(id));

    verify(jobService).recordFailure(id, boom);
  }

  @Test
  @DisplayName("a claim that fails leaves the job to the poller instead of failing the commit")
  void afterCommitClaimErrorIsContained() {
    UUID id = UUID.randomUUID();
    when(jobService.claim(id)).thenThrow(new IllegalStateException("pool exhausted"));
    JobQueuePoller inline = new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true);

    assertThatCode(() -> inline.onEnqueued(new JobEnqueued(id))).doesNotThrowAnyException();
    verify(jobService, never()).runOne(any());
  }

  @Test
  @DisplayName("a stopping instance runs nothing after commit; the job waits for a poller")
  void afterCommitSkipsWhileStopping() {
    JobQueuePoller inline = new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true);
    inline.stopClaiming();

    inline.onEnqueued(new JobEnqueued(UUID.randomUUID()));

    verify(jobService, never()).claim(any());
  }

  @Test
  @DisplayName("before the worker starts, an after-commit job is simply left to the poller")
  void afterCommitBeforeStartIsLeftToThePoller() {
    poller.onEnqueued(new JobEnqueued(UUID.randomUUID()));

    verify(jobService, never()).claim(any());
  }

  @Test
  @DisplayName("the heartbeat extends every job this instance runs, not just one")
  void heartbeatCoversConcurrentJobs() {
    UUID polled = UUID.randomUUID();
    UUID afterCommit = UUID.randomUUID();
    JobQueuePoller inline = new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true);
    when(jobService.claimNext()).thenReturn(Optional.of(polled), Optional.empty());
    when(jobService.claim(afterCommit)).thenReturn(true);
    when(jobService.heartbeat(any())).thenReturn(true);
    Mockito.doAnswer(
            inv -> {
              inline.onEnqueued(new JobEnqueued(afterCommit)); // starts while `polled` runs
              return null;
            })
        .when(jobService)
        .runOne(polled);
    Mockito.doAnswer(
            inv -> {
              inline.heartbeat(); // both run now
              return null;
            })
        .when(jobService)
        .runOne(afterCommit);

    inline.poll();

    verify(jobService).heartbeat(polled);
    verify(jobService).heartbeat(afterCommit);
  }

  @Test
  @DisplayName("a started instance runs an after-commit job on a thread of its own, then stops")
  void afterCommitRunsOnThePool() {
    UUID id = UUID.randomUUID();
    when(jobService.lease()).thenReturn(Duration.ofMinutes(2));
    when(jobService.claim(id)).thenReturn(true);
    poller.start();
    try {
      poller.onEnqueued(new JobEnqueued(id));

      verify(jobService, Mockito.timeout(5000)).runOne(id);
    } finally {
      poller.stop();
    }
    poller.onEnqueued(new JobEnqueued(UUID.randomUUID()));
    verify(jobService, times(1)).claim(any());
  }

  @Test
  @DisplayName("one job's failed lease renewal does not cost the other running jobs theirs")
  void heartbeatFailureIsIsolated() {
    UUID polled = UUID.randomUUID();
    UUID afterCommit = UUID.randomUUID();
    JobQueuePoller inline = new JobQueuePoller(jobService, 5000, Duration.ofDays(7), true);
    when(jobService.claimNext()).thenReturn(Optional.of(polled), Optional.empty());
    when(jobService.claim(afterCommit)).thenReturn(true);
    when(jobService.heartbeat(any()))
        .thenAnswer(
            inv -> {
              throw new IllegalStateException("connection reset");
            });
    Mockito.doAnswer(
            inv -> {
              inline.onEnqueued(new JobEnqueued(afterCommit));
              return null;
            })
        .when(jobService)
        .runOne(polled);
    Mockito.doAnswer(
            inv -> {
              inline.heartbeat();
              return null;
            })
        .when(jobService)
        .runOne(afterCommit);

    inline.poll();

    verify(jobService).heartbeat(polled);
    verify(jobService).heartbeat(afterCommit);
  }
}
