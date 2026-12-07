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
package io.qnop.repository;

import io.qnop.entity.RateLimitBucket;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Token buckets in PostgreSQL (issue #672). Every statement computes the refill from the database's
 * {@code now()}, so instances with drifting clocks still agree, and the consuming statement is a
 * single upsert: the row lock it takes serialises concurrent requests for one key, so no two
 * instances can both spend the last token.
 */
public interface RateLimitBucketRepository extends JpaRepository<RateLimitBucket, String> {

  /**
   * Takes one token, creating a full bucket (minus that token) if none exists. Returns the tokens
   * left, or nothing when the bucket holds less than one token after its refill — the row is then
   * left untouched.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Query(
      value =
          "INSERT INTO rate_limit_bucket AS b"
              + " (bucket_key, tokens, capacity, window_seconds, refilled_at, expires_at)"
              + " VALUES (:key, :capacity - 1, :capacity, :window, now(),"
              + " now() + make_interval(secs => :window))"
              + " ON CONFLICT (bucket_key) DO UPDATE SET"
              + " tokens = LEAST(EXCLUDED.capacity, b.tokens"
              + " + GREATEST(0, EXTRACT(EPOCH FROM now() - b.refilled_at)) * EXCLUDED.capacity"
              + " / EXCLUDED.window_seconds) - 1,"
              + " capacity = EXCLUDED.capacity,"
              + " window_seconds = EXCLUDED.window_seconds,"
              + " refilled_at = GREATEST(b.refilled_at, now()),"
              + " expires_at = now() + make_interval(secs => EXCLUDED.window_seconds)"
              + " WHERE LEAST(EXCLUDED.capacity, b.tokens"
              + " + GREATEST(0, EXTRACT(EPOCH FROM now() - b.refilled_at)) * EXCLUDED.capacity"
              + " / EXCLUDED.window_seconds) >= 1"
              + " RETURNING tokens",
      nativeQuery = true)
  List<Double> consume(
      @Param("key") String key, @Param("capacity") int capacity, @Param("window") long window);

  /** Whole seconds until the bucket holds one token again (at least 1), if the bucket exists. */
  @Query(
      value =
          "SELECT GREATEST(1, CEIL((1 - LEAST(capacity, tokens"
              + " + GREATEST(0, EXTRACT(EPOCH FROM now() - refilled_at)) * capacity"
              + " / window_seconds))"
              + " * window_seconds / capacity))::bigint"
              + " FROM rate_limit_bucket WHERE bucket_key = :key",
      nativeQuery = true)
  List<Long> secondsUntilNextToken(@Param("key") String key);

  /** Gives one token back, never beyond the capacity. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Modifying
  @Query(
      value =
          "UPDATE rate_limit_bucket SET tokens = LEAST(capacity, tokens + 1)"
              + " WHERE bucket_key = :key",
      nativeQuery = true)
  int refund(@Param("key") String key);

  /**
   * Drops up to {@code batch} buckets that have refilled completely; an absent bucket is a full
   * one. Batched, so one sweep on a request thread never turns into a long-running delete.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Modifying
  @Query(
      value =
          "DELETE FROM rate_limit_bucket WHERE ctid IN (SELECT ctid FROM rate_limit_bucket"
              + " WHERE expires_at < now() LIMIT :batch)",
      nativeQuery = true)
  int deleteFull(@Param("batch") int batch);

  /** Number of buckets stored. */
  @Query(value = "SELECT count(*) FROM rate_limit_bucket", nativeQuery = true)
  long countBuckets();

  /**
   * Drops buckets until at most {@code max} remain — the counterpart of the in-memory store's
   * {@code max-buckets} cap, so a flood of distinct keys cannot grow the table without bound.
   *
   * <p>It evicts the buckets closest to full first ({@code expires_at}), and <b>never one that is
   * empty</b>: evicting a bucket is the same as refilling it, so an attacker who floods the table
   * with fresh keys must not be able to get his own exhausted bucket — the one that is refusing him
   * — thrown out. Refused attempts do not touch a row, so "touched longest ago" would have picked
   * exactly those. If every bucket is empty the table may exceed {@code max} until they refill.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Modifying
  @Query(
      value =
          "DELETE FROM rate_limit_bucket WHERE bucket_key IN ("
              + " SELECT bucket_key FROM rate_limit_bucket"
              + " WHERE LEAST(capacity, tokens"
              + " + GREATEST(0, EXTRACT(EPOCH FROM now() - refilled_at)) * capacity"
              + " / window_seconds) >= 1"
              + " ORDER BY expires_at ASC"
              + " LIMIT GREATEST((SELECT count(*) FROM rate_limit_bucket) - :max, 0))",
      nativeQuery = true)
  int trimTo(@Param("max") long max);
}
