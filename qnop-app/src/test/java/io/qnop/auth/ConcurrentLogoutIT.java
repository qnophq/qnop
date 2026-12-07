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
package io.qnop.auth;

import static org.assertj.core.api.Assertions.assertThat;

import io.qnop.bootstrap.AbstractIntegrationTest;
import io.qnop.entity.User;
import io.qnop.repository.UserRepository;
import io.qnop.service.TokenRevocationService;
import java.time.Duration;
import java.time.Instant;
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
 * Logouts with the same access token at the same moment — two tabs, a retry, two instances — all
 * succeed and leave one denylist row (issue #1031). Before, the losers of the race hit the unique
 * constraint and answered 500. Requires Docker.
 */
class ConcurrentLogoutIT extends AbstractIntegrationTest {

  private static final int CONCURRENT = 8;

  @Autowired TokenRevocationService revocations;
  @Autowired UserRepository users;
  @Autowired JdbcTemplate jdbc;

  @Test
  @DisplayName("concurrent revocations of one token all succeed and store it once")
  void concurrentRevocationsOfOneTokenSucceed() throws Exception {
    UUID userId =
        users
            .saveAndFlush(User.external("Logout", "logout-" + UUID.randomUUID() + "@e.com"))
            .getId();
    String jti = "concurrent-" + UUID.randomUUID();
    Instant expiresAt = Instant.now().plus(Duration.ofMinutes(15));
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT);
    try {
      List<Future<Void>> results = new ArrayList<>();
      for (int i = 0; i < CONCURRENT; i++) {
        Callable<Void> revoke =
            () -> {
              start.await();
              revocations.revokeToken(jti, userId, expiresAt);
              return null;
            };
        results.add(pool.submit(revoke));
      }
      start.countDown();
      for (Future<Void> result : results) {
        result.get(30, TimeUnit.SECONDS); // throws if any revocation failed
      }
    } finally {
      pool.shutdownNow();
    }

    Integer rows =
        jdbc.queryForObject(
            "SELECT count(*) FROM revoked_token WHERE user_id = ?", Integer.class, userId);
    assertThat(rows).isEqualTo(1);
    assertThat(revocations.isRevoked(jti, userId.toString(), Instant.now().minusSeconds(1)))
        .isTrue();
  }
}
