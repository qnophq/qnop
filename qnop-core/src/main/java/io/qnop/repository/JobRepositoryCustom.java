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
package io.qnop.repository;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Native-SQL job-queue operations that Spring Data derivation can't express (ADR-0033). All of them
 * compare against the database clock ({@code now()}), never an instance's JVM clock (issue #1048).
 */
public interface JobRepositoryCustom {

  /**
   * Claims the next due {@code PENDING} job for {@code workerId}: locks it with {@code FOR UPDATE
   * SKIP LOCKED} (so concurrent workers never grab the same row), flips it to {@code RUNNING},
   * bumps {@code attempts} and the row version, records the owner and starts its lease. Returns its
   * id, or empty when nothing is due. Must run inside a transaction.
   *
   * <p>Only jobs of the given {@code types} are claimed: the ones this instance has a handler for.
   * During a rolling update an instance of the previous release therefore leaves a job type it does
   * not know to the instances that do, instead of failing it (issue #1058).
   */
  Optional<UUID> claimNext(String workerId, Collection<String> types);

  /**
   * Claims one specific job for {@code workerId} if it is still {@code PENDING} and due — the
   * run-after-commit path, which runs a job on the instance that just wrote it (issue #1058). Like
   * {@link #claimNext}, only a job of one of {@code types} is claimed. Returns false when the
   * poller of some instance got there first. Its own short transaction.
   */
  boolean claim(UUID id, String workerId, Collection<String> types);

  /**
   * Extends the lease of a job {@code workerId} is running by refreshing {@code updated_at}.
   * Returns false when the job is no longer this worker's — it was reaped, and maybe claimed by
   * another instance.
   */
  boolean heartbeat(UUID id, String workerId);

  /**
   * Marks a job {@code DONE} if {@code workerId} still holds it. Returns false, writing nothing,
   * when the lease was lost.
   */
  boolean completeIfOwned(UUID id, String workerId);

  /**
   * Reclaims {@code RUNNING} jobs whose lease ran out — no claim or heartbeat for {@code
   * leaseSeconds} — by resetting them to {@code PENDING}, due immediately, with no owner; a job
   * that already used its last attempt (its worker died without recording the outcome) becomes
   * {@code FAILED} instead of looping forever. Returns how many were reclaimed.
   */
  int reapExpiredLeases(long leaseSeconds);

  /** How many {@code RUNNING} jobs {@link #reapExpiredLeases} would reclaim now. */
  long countExpiredLeases(long leaseSeconds);

  /**
   * Deletes up to {@code limit} {@code DONE} jobs that finished more than {@code retentionSeconds}
   * ago. {@code FAILED} jobs are kept: they are rare and worth reading. Returns how many were
   * deleted.
   */
  int purgeDone(long retentionSeconds, int limit);
}
