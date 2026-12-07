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
import org.springframework.stereotype.Service;

/**
 * Rate-limit buckets in PostgreSQL, shared by every instance (issue #672, ADR-0027 amendment): with
 * several instances behind a load balancer, the configured limit holds across all of them instead
 * of once per instance. Selected with {@code qnop.auth.rate-limit.store=database}; the Helm chart
 * does so as soon as it runs more than one replica.
 *
 * <p>One upsert per attempt on the authentication paths (login, refresh, registration, password
 * reset, usage tracking). Buckets that have refilled completely are deleted at most every {@value
 * #SWEEP_INTERVAL_MINUTES} minutes per instance, on the request that comes due.
 */
@Service
public class DatabaseRateLimitStore implements RateLimitStore {

  static final long SWEEP_INTERVAL_MINUTES = 10;

  private static final Logger log = LoggerFactory.getLogger(DatabaseRateLimitStore.class);

  private final RateLimitBucketRepository buckets;
  private final Clock clock;
  private final AtomicLong nextSweepMillis = new AtomicLong();

  @Autowired
  public DatabaseRateLimitStore(RateLimitBucketRepository buckets) {
    this(buckets, Clock.systemUTC());
  }

  DatabaseRateLimitStore(RateLimitBucketRepository buckets, Clock clock) {
    this.buckets = buckets;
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
    if (now < due
        || !nextSweepMillis.compareAndSet(
            due, now + Duration.ofMinutes(SWEEP_INTERVAL_MINUTES).toMillis())) {
      return;
    }
    try {
      int removed = buckets.deleteFull();
      log.debug("Removed {} refilled rate-limit bucket(s)", removed);
    } catch (RuntimeException e) {
      // Housekeeping only: a failed sweep must not fail the request it rode on.
      log.warn("Could not remove refilled rate-limit buckets: {}", e.toString());
    }
  }
}
