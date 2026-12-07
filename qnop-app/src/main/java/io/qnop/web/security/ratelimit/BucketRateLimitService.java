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

import io.qnop.observability.metrics.AuthMeters;
import io.qnop.service.ratelimit.DatabaseRateLimitStore;
import io.qnop.service.ratelimit.RateLimitStore;
import io.qnop.service.ratelimit.RateLimitStore.Consumption;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Reusable token-bucket rate limiter (issue #18, ADR-0027). Callers pass a {@code scope} label, the
 * in-scope {@code key} (IP, subject, hashed email, …) and the bucket's capacity / refill window at
 * consume time, so one service backs every rate-limit context. Buckets are keyed {@code
 * "scope:key"}, so the same literal key in two scopes (e.g. login vs change-password) never
 * collides.
 *
 * <p>Where the buckets live is {@code qnop.auth.rate-limit.store} (issue #672): {@code memory}, the
 * default, keeps them in this instance; {@code database} keeps them in PostgreSQL, where every
 * instance draws from the same bucket — required as soon as more than one instance serves traffic,
 * or the configured limit is multiplied by the instance count.
 */
@Component
public class BucketRateLimitService {

  private static final Logger log = LoggerFactory.getLogger(BucketRateLimitService.class);

  private final RateLimitStore store;
  private final AuthMeters meters;

  @Autowired
  public BucketRateLimitService(
      @Value("${qnop.auth.rate-limit.store:memory}") String storeName,
      InMemoryRateLimitStore memory,
      DatabaseRateLimitStore database,
      AuthMeters meters) {
    this(select(storeName, memory, database), meters);
  }

  BucketRateLimitService(RateLimitStore store, AuthMeters meters) {
    this.store = store;
    this.meters = meters;
  }

  /** For tests and callers that construct the service directly: buckets in memory. */
  BucketRateLimitService(RateLimitProperties properties, AuthMeters meters) {
    this(new InMemoryRateLimitStore(properties), meters);
  }

  /**
   * A service with buckets of its own: a separate in-memory store (its own size cap), or — with
   * {@code store=database} — the shared table, where the scope in each key keeps limits apart.
   */
  static BucketRateLimitService withOwnBuckets(
      String storeName,
      RateLimitProperties properties,
      DatabaseRateLimitStore database,
      AuthMeters meters) {
    return new BucketRateLimitService(
        isDatabase(storeName) ? database : new InMemoryRateLimitStore(properties), meters);
  }

  private static boolean isDatabase(String storeName) {
    return "database".equals(normalise(storeName));
  }

  private static String normalise(String storeName) {
    return storeName == null ? "" : storeName.trim().toLowerCase(Locale.ROOT);
  }

  private static RateLimitStore select(
      String storeName, InMemoryRateLimitStore memory, DatabaseRateLimitStore database) {
    return switch (normalise(storeName)) {
      case "", "memory" -> memory;
      case "database" -> {
        log.info("Rate-limit buckets are kept in the database and shared by every instance.");
        yield database;
      }
      default ->
          throw new IllegalArgumentException(
              "qnop.auth.rate-limit.store must be 'memory' or 'database', got '" + storeName + "'");
    };
  }

  /**
   * Declares the limit {@code scope}, so its refusal series exists at 0 before the first refusal
   * (issue #984). Every limit backed by this service declares its scopes when it is created.
   */
  public void declare(String scope) {
    meters.rateLimitDeclared(scope);
  }

  /**
   * Attempts to consume one token from the bucket identified by {@code scope + key}.
   *
   * @param scope rate-limit context label (e.g. {@code "login"}, {@code "change-password"})
   * @param key the in-scope bucket identifier (IP address, subject, …)
   * @param maxAttempts bucket capacity / greedy-refill size
   * @param windowSeconds refill window in seconds
   * @return {@link RateLimitResult.Allowed} with the remaining tokens, or {@link
   *     RateLimitResult.Rejected} with the seconds to wait before the next token refills
   */
  public RateLimitResult tryConsume(String scope, String key, int maxAttempts, long windowSeconds) {
    if (maxAttempts < 1 || windowSeconds < 1) {
      // Bucket4j refuses such a bucket; the database store would divide by zero. A misconfigured
      // limit, so fail loudly rather than silently allow or block everything.
      throw new IllegalArgumentException(
          "Rate limit '"
              + scope
              + "' needs at least 1 attempt per at least 1 second, got "
              + maxAttempts
              + " per "
              + windowSeconds
              + "s");
    }
    Consumption consumption = store.tryConsume(scope + ":" + key, maxAttempts, windowSeconds);
    if (consumption.consumed()) {
      return new RateLimitResult.Allowed(consumption.remainingTokens());
    }
    // Every refusal of every limit passes here; the scope is the limit's name, never its key.
    meters.rateLimited(scope);
    return new RateLimitResult.Rejected(consumption.retryAfterSeconds());
  }

  /**
   * Gives one token back to the bucket identified by {@code scope + key}, if it still exists — used
   * by limits that should count only failed attempts (consume up front, refund on success, so a
   * burst of concurrent requests cannot overshoot the limit). Never exceeds the bucket's capacity.
   */
  public void refund(String scope, String key) {
    store.refund(scope + ":" + key);
  }
}
