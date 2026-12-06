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

import io.qnop.entity.CacheVersion;
import io.qnop.repository.CacheVersionRepository;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the in-memory caches of every instance in step with the database (issue #1029, ADR-0067).
 *
 * <p>A writer calls {@link #invalidate} inside the transaction that changes cached data; that bumps
 * the cache's row in {@code cache_version}, so the mark commits — or rolls back — with the change
 * itself. Every instance polls the versions every {@code qnop.cluster.invalidation-poll-interval}
 * (default two seconds) on a thread of its own, and runs the refresh registered with {@link
 * #onInvalidation} for every cache whose version moved. A change made on any instance therefore
 * reaches all of them within one poll interval plus the refresh itself.
 *
 * <p>Polling, not {@code LISTEN/NOTIFY}: one indexed query of a two-row table every two seconds per
 * instance is cheap, needs no long-lived connection outside the pool, and cannot miss a change
 * across a reconnect — the bound holds without a second mechanism to back it up.
 *
 * <p>The writing instance still refreshes at once after its own commit; the poll then repeats that
 * refresh once, which the caches tolerate. On start, the first poll refreshes every registered
 * cache once, closing the gap between building a cache and the first version read.
 */
@Service
public class ClusterCacheInvalidation {

  /** The application settings snapshot ({@link ApplicationSettingsService}). */
  public static final String APPLICATION_SETTINGS = "application-settings";

  /** The OIDC client registrations built from the provider rows. */
  public static final String OIDC_PROVIDERS = "oidc-providers";

  private static final Logger log = LoggerFactory.getLogger(ClusterCacheInvalidation.class);

  private final CacheVersionRepository versions;
  private final Duration pollInterval;
  private final Map<String, Runnable> refreshes = new ConcurrentHashMap<>();
  private final Map<String, Long> seen = new ConcurrentHashMap<>();
  private volatile ScheduledExecutorService poller;

  public ClusterCacheInvalidation(
      CacheVersionRepository versions,
      @Value("${qnop.cluster.invalidation-poll-interval:PT2S}") Duration pollInterval) {
    this.versions = versions;
    this.pollInterval = pollInterval;
  }

  /**
   * Marks a cache stale on every instance once the surrounding transaction commits. Must run inside
   * the transaction that changes the cached data, so the mark never outlives a rollback.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void invalidate(String cache) {
    if (versions.bump(cache) != 1) {
      throw new IllegalStateException("No cache_version row for cache '" + cache + "'");
    }
  }

  /** Registers what to run when another instance (or this one) has changed the cache. */
  public void onInvalidation(String cache, Runnable refresh) {
    refreshes.put(cache, refresh);
  }

  /** Starts polling once the application is up, on a thread no job can occupy. */
  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (poller != null) {
      return;
    }
    ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "qnop-cache-invalidation");
              thread.setDaemon(true);
              return thread;
            });
    long millis = Math.max(100, pollInterval.toMillis());
    executor.scheduleWithFixedDelay(this::pollSafely, millis, millis, TimeUnit.MILLISECONDS);
    poller = executor;
  }

  @PreDestroy
  public synchronized void stop() {
    if (poller != null) {
      poller.shutdownNow();
      poller = null;
    }
  }

  private void pollSafely() {
    try {
      poll();
    } catch (RuntimeException e) {
      // A database hiccup: the next poll tries again, and nothing is marked as seen meanwhile.
      log.warn("Could not read cache versions: {}", e.toString());
    }
  }

  /** One poll: refreshes every registered cache whose version differs from the last one seen. */
  void poll() {
    for (CacheVersion row : versions.findAll()) {
      Runnable refresh = refreshes.get(row.getCacheName());
      if (refresh == null) {
        continue;
      }
      Long last = seen.get(row.getCacheName());
      if (last != null && last == row.getVersion()) {
        continue;
      }
      try {
        refresh.run();
        seen.put(row.getCacheName(), row.getVersion());
      } catch (RuntimeException e) {
        // Not marked as seen, so the next poll retries the refresh.
        log.error("Refreshing cache '{}' after an invalidation failed", row.getCacheName(), e);
      }
    }
  }
}
