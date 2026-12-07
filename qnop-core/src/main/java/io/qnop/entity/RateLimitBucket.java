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
package io.qnop.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * A rate-limit token bucket shared by every instance (issue #672). Written only through the native
 * statements of {@link io.qnop.repository.RateLimitBucketRepository}, which compute the refill in
 * the database's clock; this mapping exists so the repository has an entity type.
 */
@Entity
@Table(name = "rate_limit_bucket")
public class RateLimitBucket {

  @Id
  @Column(name = "bucket_key", nullable = false)
  private String bucketKey;

  @Column(name = "tokens", nullable = false)
  private double tokens;

  @Column(name = "capacity", nullable = false)
  private int capacity;

  @Column(name = "window_seconds", nullable = false)
  private long windowSeconds;

  @Column(name = "refilled_at", nullable = false)
  private Instant refilledAt;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  protected RateLimitBucket() {}

  public String getBucketKey() {
    return bucketKey;
  }

  public double getTokens() {
    return tokens;
  }
}
