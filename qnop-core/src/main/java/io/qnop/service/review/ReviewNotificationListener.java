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
package io.qnop.service.review;

import io.qnop.service.job.JobEnqueuer;
import io.qnop.service.job.JobHandler;
import java.time.Instant;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Turns {@link ReviewEvent}s into notifications (issue #316) through the durable job queue (issue
 * #1058, ADR-0033).
 *
 * <p>The event is stored as a job <em>in the transaction that raised it</em> (outbox): a
 * rolled-back action never mails anyone, and a committed one is not lost when its instance stops
 * before the mail went out — which an in-memory executor could not promise during a rolling update.
 * The job runs right after the commit on the same instance, so SMTP latency stays out of the
 * request, and on any instance's poller if that one is gone.
 *
 * <p>A failure that escapes {@link ReviewNotificationService#dispatch} (the database, not a mail
 * server — one channel failing is caught per delivery there) is retried with backoff. Delivery is
 * therefore at least once: a crash after a mail was sent sends it again on the retry.
 */
@Component
public class ReviewNotificationListener implements JobHandler {

  /** The job type; stored in queued rows, so never renamed. */
  public static final String TYPE = "review.notification";

  private final ReviewNotificationService notifications;
  private final JobEnqueuer jobs;

  public ReviewNotificationListener(ReviewNotificationService notifications, JobEnqueuer jobs) {
    this.notifications = notifications;
    this.jobs = jobs;
  }

  /** Runs where the event is published — inside the action's transaction, so both commit as one. */
  @EventListener
  public void on(ReviewEvent event) {
    jobs.enqueueAndRunAfterCommit(TYPE, ReviewEventCodec.encode(event, Instant.now()));
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public void handle(String payload) {
    notifications.dispatch(ReviewEventCodec.decode(payload).event());
  }
}
