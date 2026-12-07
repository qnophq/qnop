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

import io.qnop.entity.SchedulerJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Data access for the operator-controlled scheduler-job state (issue #524, ADR-0045). Keyed by the
 * natural {@code jobId} string; there is exactly one row per catalogued job, seeded at start-up.
 */
public interface SchedulerJobRepository extends JpaRepository<SchedulerJob, String> {

  /**
   * Takes a transaction-scoped PostgreSQL advisory lock on {@code key}, released at commit or
   * rollback. Serialises first-start seeding across instances that start at once (issue #1040).
   * MANDATORY: outside a transaction the lock would be released at once and protect nothing.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  @Query(
      value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))) AS locked",
      nativeQuery = true)
  int lockForSeeding(@Param("key") String key);
}
