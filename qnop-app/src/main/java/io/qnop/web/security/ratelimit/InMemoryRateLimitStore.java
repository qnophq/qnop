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

import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.qnop.service.ratelimit.RateLimitStore;
import java.time.Duration;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Rate-limit buckets in this instance's memory (issue #18, ADR-0027): the default, and right for a
 * single instance. Bucket4j buckets in a Caffeine cache keyed {@code "scope:key"}; idle buckets
 * expire to bound memory, and the cache is size-capped against high-cardinality keys (issue #49).
 * With several instances each keeps its own buckets, so use {@link
 * io.qnop.service.ratelimit.DatabaseRateLimitStore} there (issue #672).
 */
@Component
public class InMemoryRateLimitStore implements RateLimitStore {

  /** Upper bound on how long an idle bucket lingers, independent of the caller's window. */
  private static final long MAX_BUCKET_TTL_SECONDS = 3_600;

  private final ConcurrentMap<String, Bucket> buckets;

  public InMemoryRateLimitStore(RateLimitProperties properties) {
    this.buckets =
        Caffeine.newBuilder()
            .expireAfterAccess(MAX_BUCKET_TTL_SECONDS, TimeUnit.SECONDS)
            .maximumSize(properties.maxBuckets())
            .<String, Bucket>build()
            .asMap();
  }

  @Override
  public Consumption tryConsume(String bucketKey, int capacity, long windowSeconds) {
    Bucket bucket =
        buckets.computeIfAbsent(bucketKey, ignored -> newBucket(capacity, windowSeconds));
    ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);
    if (probe.isConsumed()) {
      return Consumption.allowed(probe.getRemainingTokens());
    }
    return Consumption.refused(Duration.ofNanos(probe.getNanosToWaitForRefill()).toSeconds() + 1);
  }

  @Override
  public void refund(String bucketKey) {
    Bucket bucket = buckets.get(bucketKey);
    if (bucket != null) {
      bucket.addTokens(1);
    }
  }

  private static Bucket newBucket(int capacity, long windowSeconds) {
    return Bucket.builder()
        .addLimit(
            Bandwidth.builder()
                .capacity(capacity)
                .refillGreedy(capacity, Duration.ofSeconds(windowSeconds))
                .build())
        .build();
  }
}
