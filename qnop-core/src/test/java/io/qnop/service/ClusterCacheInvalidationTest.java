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
package io.qnop.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qnop.entity.CacheVersion;
import io.qnop.repository.CacheVersionRepository;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The poll refreshes exactly the caches whose version moved (issue #1029). */
class ClusterCacheInvalidationTest {

  private final CacheVersionRepository versions = mock(CacheVersionRepository.class);
  private final ClusterCacheInvalidation invalidation =
      new ClusterCacheInvalidation(versions, Duration.ofSeconds(2));
  private final AtomicInteger settingsRefreshes = new AtomicInteger();
  private final AtomicInteger oidcRefreshes = new AtomicInteger();

  private static CacheVersion row(String name, long version) throws Exception {
    Constructor<CacheVersion> constructor = CacheVersion.class.getDeclaredConstructor();
    constructor.setAccessible(true);
    CacheVersion row = constructor.newInstance();
    set(row, "cacheName", name);
    set(row, "version", version);
    return row;
  }

  private static void set(Object target, String field, Object value) throws Exception {
    Field f = target.getClass().getDeclaredField(field);
    f.setAccessible(true);
    f.set(target, value);
  }

  private void versions(long settings, long oidc) throws Exception {
    when(versions.findAll())
        .thenReturn(
            List.of(
                row(ClusterCacheInvalidation.APPLICATION_SETTINGS, settings),
                row(ClusterCacheInvalidation.OIDC_PROVIDERS, oidc)));
  }

  private void register() {
    invalidation.onInvalidation(
        ClusterCacheInvalidation.APPLICATION_SETTINGS, settingsRefreshes::incrementAndGet);
    invalidation.onInvalidation(
        ClusterCacheInvalidation.OIDC_PROVIDERS, oidcRefreshes::incrementAndGet);
  }

  @Test
  @DisplayName("the first poll refreshes every registered cache once, later polls only on a change")
  void refreshesOnlyWhatMoved() throws Exception {
    register();
    versions(0, 0);

    invalidation.poll();
    assertThat(settingsRefreshes).hasValue(1);
    assertThat(oidcRefreshes).hasValue(1);

    invalidation.poll();
    assertThat(settingsRefreshes).hasValue(1);
    assertThat(oidcRefreshes).hasValue(1);

    versions(1, 0);
    invalidation.poll();
    assertThat(settingsRefreshes).hasValue(2);
    assertThat(oidcRefreshes).hasValue(1);
  }

  @Test
  @DisplayName("a failed refresh is retried on the next poll")
  void failedRefreshIsRetried() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    invalidation.onInvalidation(
        ClusterCacheInvalidation.APPLICATION_SETTINGS,
        () -> {
          if (attempts.incrementAndGet() == 1) {
            throw new IllegalStateException("database hiccup");
          }
        });
    versions(3, 0);

    invalidation.poll();
    invalidation.poll();
    invalidation.poll();

    assertThat(attempts).hasValue(2);
  }

  @Test
  @DisplayName("invalidating an unknown cache fails loudly")
  void unknownCacheFails() {
    when(versions.bump("nope")).thenReturn(0);

    assertThatThrownBy(() -> invalidation.invalidate("nope"))
        .isInstanceOf(IllegalStateException.class);
  }
}
