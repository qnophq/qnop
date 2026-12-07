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
package io.qnop.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import io.qnop.service.UserService;
import io.qnop.service.scheduler.SchedulerJobBootstrap;
import io.qnop.service.scheduler.SchedulerJobCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Instances that start at the same moment on an empty database seed the first-start rows once and
 * none of them crashes (issue #1040). Threads stand in for instances: they share the database and
 * race through the same seeding code. Requires Docker.
 */
class ConcurrentFirstStartIT extends AbstractIntegrationTest {

  private static final int INSTANCES = 6;

  @Autowired UserService users;
  @Autowired SchedulerJobBootstrap schedulerJobs;
  @Autowired JdbcTemplate jdbc;

  private static <T> List<T> raceAll(Callable<T> work) throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(INSTANCES);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (int i = 0; i < INSTANCES; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return work.call();
                }));
      }
      start.countDown();
      List<T> results = new ArrayList<>();
      for (Future<T> future : futures) {
        results.add(future.get(60, TimeUnit.SECONDS)); // throws if any instance failed
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("racing instances create the initial admin once; the others find it")
  void adminIsCreatedOnce() throws Exception {
    String username = "first-start-" + UUID.randomUUID().toString().substring(0, 8);

    List<Boolean> created =
        raceAll(
            () ->
                users
                    .createAdminIfAbsent(
                        username, "Administrator", username + "@qnop.local", "Str0ng-Pass!x", true)
                    .isPresent());

    assertThat(created).filteredOn(Boolean::booleanValue).hasSize(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM qnop_user WHERE username = ?", Integer.class, username))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("racing instances seed every scheduler job exactly once")
  void schedulerJobsAreSeededOnce() throws Exception {
    jdbc.update("DELETE FROM scheduler_job");

    raceAll(
        () -> {
          schedulerJobs.run(null);
          return null;
        });

    assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduler_job", Integer.class))
        .isEqualTo(SchedulerJobCatalog.definitions().size());
  }
}
