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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qnop.entity.CacheVersion;
import io.qnop.repository.CacheVersionRepository;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The poll refreshes exactly the caches whose version moved (issue #1029). */
class ClusterCacheInvalidationTest {

  private final CacheVersionRepository versions = mock(CacheVersionRepository.class);
  // Refreshes run on the polling thread here, so each poll's effect is visible at once.
  private final ClusterCacheInvalidation invalidation =
      new ClusterCacheInvalidation(
          versions, Duration.ofSeconds(2), cache -> Runnable::run, Clock.systemUTC());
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
    invalidation.register(
        ClusterCacheInvalidation.APPLICATION_SETTINGS, settingsRefreshes::incrementAndGet);
    invalidation.register(ClusterCacheInvalidation.OIDC_PROVIDERS, oidcRefreshes::incrementAndGet);
  }

  @Test
  @DisplayName("a cache registered at version n is refreshed only once the version moves")
  void refreshesOnlyWhatMoved() throws Exception {
    when(versions.findById(ClusterCacheInvalidation.APPLICATION_SETTINGS))
        .thenReturn(Optional.of(row(ClusterCacheInvalidation.APPLICATION_SETTINGS, 0)));
    when(versions.findById(ClusterCacheInvalidation.OIDC_PROVIDERS))
        .thenReturn(Optional.of(row(ClusterCacheInvalidation.OIDC_PROVIDERS, 0)));
    register();
    versions(0, 0);

    // The caches were built right after registering: nothing to do yet (no double start-up work).
    invalidation.poll();
    assertThat(settingsRefreshes).hasValue(0);
    assertThat(oidcRefreshes).hasValue(0);

    versions(1, 0);
    invalidation.poll();
    invalidation.poll();
    assertThat(settingsRefreshes).hasValue(1);
    assertThat(oidcRefreshes).hasValue(0);
  }

  @Test
  @DisplayName("if the version could not be read at registration, the first poll refreshes")
  void unknownStartingVersionRefreshes() throws Exception {
    when(versions.findById(anyString())).thenThrow(new IllegalStateException("db down"));
    register();
    versions(4, 4);

    invalidation.poll();

    assertThat(settingsRefreshes).hasValue(1);
    assertThat(oidcRefreshes).hasValue(1);
  }

  @Test
  @DisplayName("a poll interval that is not positive is refused at start-up")
  void nonPositiveIntervalIsRefused() {
    assertThatThrownBy(() -> new ClusterCacheInvalidation(versions, Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("a failed refresh is retried on the next poll")
  void failedRefreshIsRetried() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    invalidation.register(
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
