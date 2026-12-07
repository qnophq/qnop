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
package io.qnop.service.scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The fixed catalogue of maintenance sweeps the scheduler dashboard surfaces (issue #524,
 * ADR-0045). The set is closed and lives in code: each {@link SchedulerJobDefinition} names a job,
 * its cron, and whether it is dry-run-capable. The two internal poller/reaper jobs of the durable
 * job queue (ADR-0033) are deliberately excluded — they are engine internals, not operator-facing
 * maintenance.
 *
 * <p>The {@code jobId} constants are compile-time-constant strings so they double as the
 * {@code @SchedulerLock} names on the owning service methods — one source of truth, no drift.
 */
public final class SchedulerJobCatalog {

  /**
   * How long a cron-triggered job keeps its lock at least (issue #1046). Instances fire a cron
   * trigger on their own clocks while ShedLock compares on the database clock; a job that finishes
   * in milliseconds would otherwise release the lock before an instance whose clock runs behind has
   * fired, and that instance would run it again in the same tick. One minute absorbs clock skew up
   * to a minute. No cron may fire more often than this hold, or the ticks inside it are skipped;
   * the built-in crons fire hourly at most. A manual run asked for within that minute is refused as
   * busy. Configurable as {@code qnop.cluster.cron-lock-at-least}; the integration tests set it to
   * zero so that they can call a job twice in a row.
   */
  public static final String CRON_LOCK_AT_LEAST = "${qnop.cluster.cron-lock-at-least:PT1M}";

  /**
   * The shortest {@code lockAtMostFor} a cron-triggered job may declare, and the bound the minimum
   * hold must stay below (issue #1046): ShedLock refuses a lock whose {@code lockAtLeastFor}
   * exceeds its {@code lockAtMostFor}, and the job would then never run. The ArchUnit rule checks
   * the jobs; {@code SchedulingConfiguration} checks the configured hold at start-up.
   */
  public static final Duration CRON_LOCK_AT_MOST_MIN = Duration.ofMinutes(5);

  public static final String EMAIL_VERIFICATION_TOKEN_SWEEP = "emailVerificationTokenSweep";
  public static final String PASSWORD_RESET_TOKEN_SWEEP = "passwordResetTokenSweep";
  public static final String REFRESH_TOKEN_SWEEP = "refreshTokenSweep";
  public static final String REVOKED_TOKEN_SWEEP = "revokedTokenSweep";
  public static final String STORAGE_ORPHAN_REAPER = "storageOrphanReaper";
  public static final String REVIEW_ARCHIVE = "reviewArchive";
  public static final String REVIEW_PURGE = "reviewPurge";
  public static final String NOTIFICATION_SWEEP = "notificationSweep";
  public static final String NOTIFICATION_DIGEST = "notificationDigest";
  public static final String AUDIT_CHAIN_VERIFY = "auditChainVerify";

  private static final List<SchedulerJobDefinition> DEFINITIONS =
      List.of(
          new SchedulerJobDefinition(
              EMAIL_VERIFICATION_TOKEN_SWEEP,
              "Email-verification token sweep",
              "Purges expired e-mail verification tokens so the table does not grow unbounded.",
              "0 30 3 * * *",
              false,
              true,
              false),
          new SchedulerJobDefinition(
              PASSWORD_RESET_TOKEN_SWEEP,
              "Password-reset token sweep",
              "Purges expired password-reset tokens once they can no longer be redeemed.",
              "0 35 3 * * *",
              false,
              true,
              false),
          new SchedulerJobDefinition(
              REFRESH_TOKEN_SWEEP,
              "Refresh token sweep",
              "Deletes expired refresh tokens; reuse-detection is moot once a token has expired.",
              "0 40 3 * * *",
              false,
              true,
              false),
          new SchedulerJobDefinition(
              REVOKED_TOKEN_SWEEP,
              "Revoked access-token sweep",
              "Drops revoked access-token denylist rows once their own expiry has passed.",
              "0 45 3 * * *",
              false,
              true,
              false),
          // Self-transactional (issue #987): it claims and deletes one orphan per
          // transaction. Inside the gate's transaction an object would be deleted
          // long before its row, and a rollback at the end would bring back the row
          // without its object, for an upload to commit.
          new SchedulerJobDefinition(
              STORAGE_ORPHAN_REAPER,
              "Storage orphan reaper",
              "Deletes uploaded-but-uncommitted storage objects older than the grace period.",
              "0 30 3 * * *",
              true,
              true,
              true),
          new SchedulerJobDefinition(
              REVIEW_ARCHIVE,
              "Review archive",
              "Archives reviews closed (finalized/cancelled) longer than the retention window,"
                  + " moving them out of the active lists.",
              "0 50 3 * * *",
              true,
              true,
              false),
          // Irreversible, so it ships DISABLED (issue #577): purging needs a deliberate
          // operator act on top of the retention setting. Self-transactional, because it
          // commits one review per transaction and deletes storage only after each commit.
          new SchedulerJobDefinition(
              REVIEW_PURGE,
              "Review purge",
              "Permanently deletes reviews archived longer than the purge retention window,"
                  + " including storage objects no surviving document references.",
              "0 55 3 * * *",
              true,
              false,
              true),
          // Ships ENABLED, unlike the purge above (issue #626): it removes only the record
          // that something was announced — the review, annotation and comment it points at
          // survive — so the retention window, not a second opt-in, is the control.
          // Self-transactional because it commits one bounded batch at a time.
          new SchedulerJobDefinition(
              NOTIFICATION_SWEEP,
              "Notification sweep",
              "Deletes in-app notifications older than the notification retention window, read"
                  + " or not.",
              "0 15 4 * * *",
              true,
              true,
              true),
          // Hourly, and that is the point rather than an accident (issue #680):
          // it sends to whoever has reached 08:00 in their own timezone since the
          // last run, which a single daily run cannot do for more than one zone —
          // and an hourly grid alone would miss the half-hour offsets.
          new SchedulerJobDefinition(
              NOTIFICATION_DIGEST,
              "Review digest",
              "Sends each recipient one summary of their unread review notifications, in their own"
                  + " morning. Recipients on immediate or no mail are skipped, and a quiet day"
                  + " sends nothing.",
              "0 5 * * * *",
              true,
              true,
              // Self-transactional (issue #680): a digest is sent per recipient and
              // its watermark committed with it. Inside the gate's transaction the
              // watermarks would all commit at the end, so a crash after fifty
              // recipients would roll back fifty watermarks whose mails are already
              // delivered — and the next run would send them again. Mail cannot be
              // rolled back, so the commit must not be deferred past it.
              true),
          // Read-only, so nothing to dry-run (issue #928, ADR-0043). Self-transactional:
          // the walk needs its own repeatable-read snapshot, and a break is recorded in a
          // separate transaction before the run fails.
          new SchedulerJobDefinition(
              AUDIT_CHAIN_VERIFY,
              "Audit chain verification",
              "Recomputes the audit trail's hash chain and checks that no audit event was altered"
                  + " or removed outside a sanctioned review deletion. A break fails the run and"
                  + " is recorded in the audit trail.",
              "0 0 5 * * *",
              false,
              true,
              true));

  private static final List<String> IDS =
      DEFINITIONS.stream().map(SchedulerJobDefinition::jobId).toList();

  private SchedulerJobCatalog() {}

  /** All catalogued jobs, in a stable dashboard order. */
  public static List<SchedulerJobDefinition> definitions() {
    return DEFINITIONS;
  }

  /** The catalogued job ids, in the same stable order. */
  public static List<String> jobIds() {
    return IDS;
  }

  /** The definition for a job id, if it is catalogued. */
  public static Optional<SchedulerJobDefinition> find(String jobId) {
    return DEFINITIONS.stream().filter(definition -> definition.jobId().equals(jobId)).findFirst();
  }
}
