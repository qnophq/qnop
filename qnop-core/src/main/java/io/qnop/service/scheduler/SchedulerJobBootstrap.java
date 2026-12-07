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

import io.qnop.entity.SchedulerJob;
import io.qnop.repository.SchedulerJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Seeds a {@code scheduler_job} row for every catalogued job at start-up (issue #524, ADR-0045).
 * Idempotent: an existing row (with its operator settings and last-run history) is left untouched,
 * so a restart never resets an admin's toggles. A fresh install gets each job at its catalogued
 * {@code enabledByDefault} — every maintenance sweep on, the irreversible review purge off (issue
 * #577) — and none in dry-run. Missing rows are harmless anyway (the gate falls back to the same
 * default), but seeding means the dashboard shows the full set immediately.
 */
@Component
public class SchedulerJobBootstrap implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(SchedulerJobBootstrap.class);

  /** The advisory-lock key every creator of a scheduler-job row takes (issue #1040). */
  static final String SEEDING_LOCK = "qnop:bootstrap-scheduler-jobs";

  private final SchedulerJobRepository jobs;
  private final TransactionTemplate transactions;

  public SchedulerJobBootstrap(
      SchedulerJobRepository jobs, PlatformTransactionManager transactionManager) {
    this.jobs = jobs;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  @Override
  public void run(ApplicationArguments args) {
    transactions.executeWithoutResult(status -> seed());
  }

  /**
   * Inserts the missing rows under an advisory lock (issue #1040): instances that start at once on
   * an empty database seed one after the other, and the later ones find nothing to do.
   */
  private void seed() {
    jobs.lockForSeeding(SEEDING_LOCK);
    int seeded = 0;
    for (SchedulerJobDefinition definition : SchedulerJobCatalog.definitions()) {
      if (!jobs.existsById(definition.jobId())) {
        jobs.save(SchedulerJob.seed(definition.jobId(), definition.enabledByDefault()));
        seeded++;
      }
    }
    if (seeded > 0) {
      log.info("Seeded {} scheduler-job row(s).", seeded);
    }
  }
}
