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
package io.qnop.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.qnop.bootstrap.AbstractIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * With {@code qnop.auth.rate-limit.store=database} the login limit lives in the shared table and
 * still answers {@code 429} with {@code Retry-After} (issue #672). Requires Docker.
 */
@TestPropertySource(properties = "qnop.auth.rate-limit.store=database")
class DatabaseRateLimitWiringIT extends AbstractIntegrationTest {

  private static final int LOGIN_LIMIT = 10;

  @LocalServerPort int port;
  @Autowired JdbcTemplate jdbc;

  private java.net.http.HttpResponse<String> login(int attempt) throws Exception {
    String body =
        "{\"usernameOrEmail\":\"nobody-672-"
            + attempt
            + "-"
            + UUID.randomUUID()
            + "@example.com\",\"password\":\"wrong-password\"}";
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
                .header("Content-Type", "application/json")
                .POST(BodyPublishers.ofString(body))
                .build(),
            BodyHandlers.ofString());
  }

  @Test
  @DisplayName("the login limit is kept in the database and still refuses with Retry-After")
  void loginLimitUsesTheSharedTable() throws Exception {
    for (int attempt = 1; attempt <= LOGIN_LIMIT; attempt++) {
      // 401, not merely "not 429": a failing store must not hide behind any other status.
      assertThat(login(attempt).statusCode()).as("attempt %d", attempt).isEqualTo(401);
    }
    var refused = login(LOGIN_LIMIT + 1);

    assertThat(refused.statusCode()).isEqualTo(429);
    assertThat(refused.headers().firstValue("Retry-After")).isPresent();
    Integer rows =
        jdbc.queryForObject(
            "SELECT count(*) FROM rate_limit_bucket WHERE bucket_key LIKE 'login:%'",
            Integer.class);
    assertThat(rows).isPositive();
    // The per-account limits share the table too, not a store of their own in memory.
    Integer accountRows =
        jdbc.queryForObject(
            "SELECT count(*) FROM rate_limit_bucket WHERE bucket_key LIKE 'login-account%'",
            Integer.class);
    assertThat(accountRows).isPositive();
  }
}
