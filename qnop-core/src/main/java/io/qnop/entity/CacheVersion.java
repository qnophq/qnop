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

/**
 * The version of one cache every instance keeps in memory (issue #1029, ADR-0067). A writer bumps
 * it in the transaction that changes the cached data; every instance polls the versions and reloads
 * a cache whose version moved.
 */
@Entity
@Table(name = "cache_version")
public class CacheVersion {

  @Id
  @Column(name = "cache_name", nullable = false, length = 64)
  private String cacheName;

  @Column(name = "version", nullable = false)
  private long version;

  protected CacheVersion() {}

  public String getCacheName() {
    return cacheName;
  }

  public long getVersion() {
    return version;
  }
}
