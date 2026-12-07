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

import io.qnop.repository.RateLimitBucketRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Rate-limit buckets in PostgreSQL, shared by every instance (issue #672, ADR-0027 amendment): with
 * several instances behind a load balancer, the configured limit holds across all of them instead
 * of once per instance. Selected with {@code qnop.auth.rate-limit.store=database}; the Helm chart
 * does so as soon as it runs more than one replica.
 *
 * <p>One upsert per attempt on the authentication paths (login, refresh, registration, password
 * reset, usage tracking). At most once a minute per instance, on the request that comes due,
 * buckets that have refilled completely are deleted and the table is trimmed to {@code
 * qnop.auth.rate-limit.max-buckets} (default 100 000), dropping the buckets touched longest ago —
 * the same bound and eviction as the in-memory store, so a flood of distinct keys cannot grow it
 * without limit.
 */
@Service
public class DatabaseRateLimitStore implements RateLimitStore {

  static final Duration SWEEP_INTERVAL = Duration.ofMinutes(1);

  private static final Logger log = LoggerFactory.getLogger(DatabaseRateLimitStore.class);

  private final RateLimitBucketRepository buckets;
  private final long maxBuckets;
  private final Clock clock;
  private final AtomicLong nextSweepMillis = new AtomicLong();

  @Autowired
  public DatabaseRateLimitStore(
      RateLimitBucketRepository buckets,
      @Value("${qnop.auth.rate-limit.max-buckets:100000}") long maxBuckets) {
    this(buckets, maxBuckets, Clock.systemUTC());
  }

  DatabaseRateLimitStore(RateLimitBucketRepository buckets, long maxBuckets, Clock clock) {
    this.buckets = buckets;
    this.maxBuckets = maxBuckets;
    this.clock = clock;
  }

  @Override
  public Consumption tryConsume(String bucketKey, int capacity, long windowSeconds) {
    sweepWhenDue();
    List<Double> left = buckets.consume(bucketKey, capacity, windowSeconds);
    if (!left.isEmpty()) {
      return Consumption.allowed((long) Math.floor(left.get(0)));
    }
    List<Long> wait = buckets.secondsUntilNextToken(bucketKey);
    return Consumption.refused(wait.isEmpty() ? 1 : wait.get(0));
  }

  @Override
  public void refund(String bucketKey) {
    buckets.refund(bucketKey);
  }

  private void sweepWhenDue() {
    long now = clock.millis();
    long due = nextSweepMillis.get();
    if (now < due || !nextSweepMillis.compareAndSet(due, now + SWEEP_INTERVAL.toMillis())) {
      return;
    }
    try {
      int removed = buckets.deleteFull();
      if (buckets.countBuckets() > maxBuckets) {
        int evicted = buckets.trimTo(maxBuckets);
        log.warn(
            "More than {} rate-limit buckets; dropped the {} touched longest ago. Many distinct"
                + " clients, or one rotating its address — check trusted-proxy-cidrs.",
            maxBuckets,
            evicted);
      }
      log.debug("Removed {} refilled rate-limit bucket(s)", removed);
    } catch (RuntimeException e) {
      // Housekeeping only: a failed sweep must not fail the request it rode on.
      log.warn("Could not remove refilled rate-limit buckets: {}", e.toString());
    }
  }
}
