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
import io.qnop.repository.RateLimitBucketRepository;
import io.qnop.service.ratelimit.DatabaseRateLimitStore;
import io.qnop.service.ratelimit.RateLimitStore;
import io.qnop.service.ratelimit.RateLimitStore.Consumption;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Rate-limit buckets in PostgreSQL hold across instances (issue #672, ADR-0027 amendment). Two
 * store objects stand for two instances: they share the table and nothing else. Requires Docker.
 */
class DatabaseRateLimitStoreIT extends AbstractIntegrationTest {

  @Autowired RateLimitBucketRepository buckets;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactions;

  private RateLimitStore instance() {
    return new DatabaseRateLimitStore(buckets, 100_000);
  }

  private static String key() {
    return "test:" + UUID.randomUUID();
  }

  @Test
  @DisplayName("two instances draw from one bucket: the limit is not multiplied")
  void limitHoldsAcrossInstances() {
    RateLimitStore a = instance();
    RateLimitStore b = instance();
    String key = key();

    for (int i = 0; i < 3; i++) {
      assertThat(a.tryConsume(key, 5, 600).consumed()).isTrue();
    }
    assertThat(b.tryConsume(key, 5, 600).consumed()).isTrue();
    Consumption last = b.tryConsume(key, 5, 600);
    assertThat(last.consumed()).isTrue();
    assertThat(last.remainingTokens()).isZero();

    assertThat(a.tryConsume(key, 5, 600).consumed()).isFalse();
    assertThat(b.tryConsume(key, 5, 600).consumed()).isFalse();
  }

  @Test
  @DisplayName("Retry-After is the time to the next token of the shared bucket")
  void retryAfterIsAccurate() {
    RateLimitStore store = instance();
    String key = key();
    store.tryConsume(key, 2, 60);
    store.tryConsume(key, 2, 60);

    Consumption refused = instance().tryConsume(key, 2, 60);

    // Two tokens per sixty seconds: one every thirty.
    assertThat(refused.consumed()).isFalse();
    assertThat(refused.retryAfterSeconds()).isBetween(29L, 31L);
  }

  @Test
  @DisplayName("the bucket refills continuously")
  void refills() throws InterruptedException {
    RateLimitStore store = instance();
    String key = key();
    store.tryConsume(key, 1, 1);
    assertThat(store.tryConsume(key, 1, 1).consumed()).isFalse();

    Thread.sleep(2_000); // twice the one-second refill: robust against a slow run

    assertThat(store.tryConsume(key, 1, 1).consumed()).isTrue();
  }

  @Test
  @DisplayName("refused attempts do not push the next token further away")
  void refusalsDoNotDelayTheNextToken() {
    RateLimitStore store = instance();
    String key = key();
    store.tryConsume(key, 1, 60);
    long first = store.tryConsume(key, 1, 60).retryAfterSeconds();
    for (int i = 0; i < 5; i++) {
      store.tryConsume(key, 1, 60);
    }

    long later = store.tryConsume(key, 1, 60).retryAfterSeconds();

    assertThat(later).isLessThanOrEqualTo(first);
  }

  @Test
  @DisplayName("a refund on one instance is a token for the other")
  void refundIsShared() {
    String key = key();
    RateLimitStore a = instance();
    a.tryConsume(key, 1, 600);
    assertThat(a.tryConsume(key, 1, 600).consumed()).isFalse();

    instance().refund(key);

    assertThat(a.tryConsume(key, 1, 600).consumed()).isTrue();
  }

  @Test
  @DisplayName("concurrent requests cannot spend more tokens than the bucket holds")
  void concurrentConsumptionDoesNotOvershoot() throws Exception {
    String key = key();
    int capacity = 10;
    int requests = 30;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(requests);
    List<Future<Boolean>> results = new ArrayList<>();
    try {
      for (int i = 0; i < requests; i++) {
        RateLimitStore store = instance(); // every request on an "instance" of its own
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return store.tryConsume(key, capacity, 600).consumed();
                }));
      }
      start.countDown();
      int allowed = 0;
      for (Future<Boolean> result : results) {
        if (result.get(30, TimeUnit.SECONDS)) {
          allowed++;
        }
      }
      assertThat(allowed).isEqualTo(capacity);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  @DisplayName("the table is trimmed to max-buckets, closest-to-full first, never an empty bucket")
  void tableIsBoundedWithoutEvictingEmptyBuckets() {
    jdbc.update("DELETE FROM rate_limit_bucket");
    // The bucket that is refusing an attacker: empty, touched longest ago.
    String exhausted = key();
    RateLimitStore store = instance();
    store.tryConsume(exhausted, 1, 3600);
    store.tryConsume(exhausted, 1, 3600); // refused
    jdbc.update(
        "UPDATE rate_limit_bucket SET refilled_at = now() - interval '1 minute' WHERE bucket_key = ?",
        exhausted);
    // A flood of fresh keys, each still holding tokens.
    String soonFull = key();
    String laterFull = key();
    store.tryConsume(soonFull, 5, 60);
    store.tryConsume(laterFull, 5, 600);

    buckets.trimTo(1);

    assertThat(buckets.existsById(exhausted)).as("an empty bucket is never evicted").isTrue();
    assertThat(buckets.existsById(soonFull)).as("closest to full goes first").isFalse();
    assertThat(buckets.existsById(laterFull)).isFalse();
    assertThat(store.tryConsume(exhausted, 1, 3600).consumed()).isFalse();
  }

  @Test
  @DisplayName("a token spent inside a transaction that rolls back stays spent")
  void consumptionSurvivesTheCallersRollback() {
    String key = key();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              instance().tryConsume(key, 1, 600);
              status.setRollbackOnly();
            });

    assertThat(instance().tryConsume(key, 1, 600).consumed()).isFalse();
  }

  @Test
  @DisplayName("buckets that have refilled completely are swept")
  void fullBucketsAreSwept() {
    String key = key();
    instance().tryConsume(key, 5, 600);
    jdbc.update(
        "UPDATE rate_limit_bucket SET expires_at = now() - interval '1 second' WHERE bucket_key = ?",
        key);

    buckets.deleteFull(10_000);

    assertThat(buckets.existsById(key)).isFalse();
  }
}
