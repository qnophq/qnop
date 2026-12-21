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
package io.qnop.service.notification;

import io.qnop.service.TeamInvitationCreated;
import io.qnop.service.job.JobEnqueuer;
import io.qnop.service.job.JobHandler;
import io.qnop.service.job.JobPayloadCodec;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Turns committed team invitations into notifications (issue #948) through the durable job queue
 * (issue #1058), the same way review events reach theirs: the invitation is stored as a job in the
 * transaction that created it, so a rolled-back invitation tells nobody and a committed one is not
 * lost when its instance stops. The job runs right after the commit, off the request thread.
 */
@Component
public class TeamInvitationNotificationListener implements JobHandler {

  /** The job type; stored in queued rows, so never renamed. */
  public static final String TYPE = "team.invitation-notification";

  private final TeamInvitationNotifier notifier;
  private final JobEnqueuer jobs;

  public TeamInvitationNotificationListener(TeamInvitationNotifier notifier, JobEnqueuer jobs) {
    this.notifier = notifier;
    this.jobs = jobs;
  }

  /** Runs where the event is published — inside the invitation's transaction. */
  @EventListener
  public void on(TeamInvitationCreated event) {
    jobs.enqueueAndRunAfterCommit(TYPE, JobPayloadCodec.serializeRecord(event));
  }

  @Override
  public String type() {
    return TYPE;
  }

  @Override
  public void handle(String payload) {
    notifier.dispatch(JobPayloadCodec.deserializeRecord(payload, TeamInvitationCreated.class));
  }
}
