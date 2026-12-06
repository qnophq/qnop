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
package io.qnop.web.security.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import io.qnop.bootstrap.AbstractIntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

/**
 * The per-IP login limit holds with {@code server.forward-headers-strategy: framework}, the setting
 * docs/DEPLOYMENT.md recommends behind a TLS proxy (issue #1019). Spring's {@code
 * ForwardedHeaderFilter} then rewrites the request's remote address from {@code X-Forwarded-For}; a
 * client that sends a different header value on every attempt must still land in one bucket,
 * because the trusted-proxy list is empty and the connection comes from loopback. Requires Docker.
 */
// An hour-long login window: the default 60 s refills a token every 6 s, so a slow runner could
// let the eleventh attempt through and fail the test for the wrong reason.
@TestPropertySource(
    properties = {
      "server.forward-headers-strategy=framework",
      "qnop.auth.rate-limit.login.window-seconds=3600"
    })
class ForwardedHeadersRateLimitIT extends AbstractIntegrationTest {

  private static final int LOGIN_LIMIT = 10;

  @LocalServerPort int port;

  /**
   * A different unknown account on every attempt, so only the per-IP bucket can throttle — the
   * per-account limit would otherwise stop the burst on its own and hide a rotated IP key.
   */
  private int postLoginFrom(String forwardedFor, int attempt) throws Exception {
    String body =
        "{\"usernameOrEmail\":\"nobody-1019-"
            + attempt
            + "@example.com\",\"password\":\"wrong-password\"}";
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/login"))
            .header("Content-Type", "application/json")
            .header("X-Forwarded-For", forwardedFor)
            .POST(BodyPublishers.ofString(body))
            .build();
    return HttpClient.newHttpClient().send(request, BodyHandlers.ofString()).statusCode();
  }

  @Test
  @DisplayName("a client choosing its own X-Forwarded-For still exhausts its one bucket")
  void spoofedForwardedForDoesNotRotateTheBucket() throws Exception {
    for (int attempt = 1; attempt <= LOGIN_LIMIT; attempt++) {
      assertThat(postLoginFrom("198.51.100." + attempt, attempt))
          .as("attempt %d within the limit must not be rate-limited", attempt)
          .isNotEqualTo(429);
    }

    assertThat(postLoginFrom("198.51.100.250", LOGIN_LIMIT + 1)).isEqualTo(429);
  }
}
