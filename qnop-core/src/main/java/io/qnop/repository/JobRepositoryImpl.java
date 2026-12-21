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

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Native-SQL claim, lease and reaper for the job queue (ADR-0033). Spring Data wires this in
 * automatically as the {@code Impl} fragment of {@link JobRepository}.
 *
 * <p>Claiming is two steps in one transaction: a {@code SELECT … FOR UPDATE SKIP LOCKED} locks the
 * next due row (a plain select returns its id reliably, avoiding Hibernate's awkward handling of
 * {@code UPDATE … RETURNING}), then an {@code UPDATE} flips the already-locked row to {@code
 * RUNNING}. Concurrent workers skip locked rows, so no job is claimed twice.
 *
 * <p>The lease (issue #1048) is {@code updated_at}: the claim sets it, the running worker's
 * heartbeat refreshes it, and the reaper reclaims a {@code RUNNING} job only once it is older than
 * the lease. Claim and reaper bump {@code version}, so a worker that lost its lease cannot save
 * over the job with a stale entity either. Every timestamp is the database's {@code now()}.
 */
public class JobRepositoryImpl implements JobRepositoryCustom {

  /**
   * A job claimed by a previous release has no owner and no heartbeat; its worker never refreshes
   * it, so it keeps the previous release's five-minute threshold during a rolling update.
   */
  static final long LEGACY_STALE_SECONDS = 300;

  /** A RUNNING job's lease has run out; ownerless ones get the previous release's threshold. */
  private static final String EXPIRED =
      """
      updated_at < now() - make_interval(secs => CASE
          WHEN locked_by IS NULL THEN GREATEST(:leaseSeconds, :legacySeconds)
          ELSE :leaseSeconds END)
      """;

  @PersistenceContext private EntityManager entityManager;

  @Override
  public Optional<UUID> claimNext(String workerId, Collection<String> types) {
    if (types.isEmpty()) {
      return Optional.empty();
    }
    List<?> raw =
        entityManager
            .createNativeQuery(
                """
                SELECT id FROM job
                WHERE status = 'PENDING' AND run_after <= now() AND type IN (:types)
                ORDER BY run_after, created_at
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """)
            .setParameter("types", types)
            .getResultList();
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    UUID id = (UUID) raw.get(0);
    entityManager
        .createNativeQuery(
            """
            UPDATE job SET status = 'RUNNING', attempts = attempts + 1, locked_by = :workerId,
                           updated_at = now(), version = version + 1
            WHERE id = :id
            """)
        .setParameter("workerId", workerId)
        .setParameter("id", id)
        .executeUpdate();
    return Optional.of(id);
  }

  @Override
  @Transactional // its own short transaction, committed before the handler runs (#314)
  public boolean claim(UUID id, String workerId, Collection<String> types) {
    if (types.isEmpty()) {
      return false;
    }
    // A poller holding the row lock makes this wait for its commit; the re-checked status then
    // no longer matches, so the job is never claimed twice. No run_after check: the job was just
    // enqueued to run now, and run_after comes from the instance's clock, which may be ahead of
    // the database's.
    return entityManager
            .createNativeQuery(
                """
                UPDATE job SET status = 'RUNNING', attempts = attempts + 1, locked_by = :workerId,
                               updated_at = now(), version = version + 1
                WHERE id = :id AND status = 'PENDING' AND type IN (:types)
                """)
            .setParameter("id", id)
            .setParameter("workerId", workerId)
            .setParameter("types", types)
            .executeUpdate()
        == 1;
  }

  @Override
  @Transactional // its own short transaction: callers hold none while a handler runs (#314)
  public boolean heartbeat(UUID id, String workerId) {
    return entityManager
            .createNativeQuery(
                """
                UPDATE job SET updated_at = now()
                WHERE id = :id AND status = 'RUNNING' AND locked_by = :workerId
                """)
            .setParameter("id", id)
            .setParameter("workerId", workerId)
            .executeUpdate()
        == 1;
  }

  @Override
  @Transactional // its own short transaction: callers hold none while a handler runs (#314)
  public boolean completeIfOwned(UUID id, String workerId) {
    return entityManager
            .createNativeQuery(
                """
                UPDATE job SET status = 'DONE', last_error = NULL, updated_at = now(),
                               version = version + 1
                WHERE id = :id AND status = 'RUNNING' AND locked_by = :workerId
                """)
            .setParameter("id", id)
            .setParameter("workerId", workerId)
            .executeUpdate()
        == 1;
  }

  @Override
  public int reapExpiredLeases(long leaseSeconds) {
    return entityManager
        .createNativeQuery(
            """
            UPDATE job SET status = CASE WHEN attempts >= max_attempts THEN 'FAILED'
                                         ELSE 'PENDING' END,
                           last_error = CASE WHEN attempts >= max_attempts
                                             THEN 'Lease expired on the last attempt'
                                             ELSE last_error END,
                           locked_by = NULL, run_after = now(),
                           updated_at = now(), version = version + 1
            WHERE status = 'RUNNING' AND\s"""
                + EXPIRED)
        .setParameter("legacySeconds", LEGACY_STALE_SECONDS)
        .setParameter("leaseSeconds", leaseSeconds)
        .executeUpdate();
  }

  @Override
  public long countExpiredLeases(long leaseSeconds) {
    Object count =
        entityManager
            .createNativeQuery("SELECT count(*) FROM job WHERE status = 'RUNNING' AND " + EXPIRED)
            .setParameter("legacySeconds", LEGACY_STALE_SECONDS)
            .setParameter("leaseSeconds", leaseSeconds)
            .getSingleResult();
    return ((Number) count).longValue();
  }

  @Override
  public int purgeDone(long retentionSeconds, int limit) {
    return entityManager
        .createNativeQuery(
            """
            DELETE FROM job WHERE id IN (
                SELECT id FROM job
                WHERE status = 'DONE' AND updated_at < now() - make_interval(secs => :retention)
                LIMIT :limit)
            """)
        .setParameter("retention", retentionSeconds)
        .setParameter("limit", limit)
        .executeUpdate();
  }
}
