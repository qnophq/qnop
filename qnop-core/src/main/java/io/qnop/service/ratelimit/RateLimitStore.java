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
package io.qnop.service.ratelimit;

/**
 * Where rate-limit token buckets live (issue #672, ADR-0027 amendment). Each bucket refills
 * continuously: {@code capacity} tokens per {@code windowSeconds}, never more than {@code capacity}
 * at once. Implementations: in the instance's memory (the default, one instance) and in PostgreSQL
 * ({@code qnop.auth.rate-limit.store=database}), where every instance draws from the same bucket.
 */
public interface RateLimitStore {

  /** Takes one token from the bucket {@code bucketKey}, creating a full one if it is absent. */
  Consumption tryConsume(String bucketKey, int capacity, long windowSeconds);

  /** Gives one token back, never beyond the bucket's capacity; nothing if the bucket is gone. */
  void refund(String bucketKey);

  /**
   * The outcome of one attempt.
   *
   * @param consumed whether a token was taken
   * @param remainingTokens whole tokens left after a consumption (0 when refused)
   * @param retryAfterSeconds when refused, seconds until the next token is available (at least 1)
   */
  record Consumption(boolean consumed, long remainingTokens, long retryAfterSeconds) {

    public static Consumption allowed(long remainingTokens) {
      return new Consumption(true, remainingTokens, 0);
    }

    public static Consumption refused(long retryAfterSeconds) {
      return new Consumption(false, 0, Math.max(1, retryAfterSeconds));
    }
  }
}
