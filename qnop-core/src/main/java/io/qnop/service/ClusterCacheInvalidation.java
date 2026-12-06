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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
 * (default two seconds) on a thread of its own, and runs the refresh {@linkplain #register
 * registered} for every cache whose version moved. Each cache refreshes on its own thread, so a
 * slow one (OIDC discovery goes over the network) cannot hold up another. A change made on any
 * instance therefore reaches all of them within one poll interval plus that cache's refresh.
 *
 * <p>Polling, not {@code LISTEN/NOTIFY}: one query of a two-row table per interval and instance is
 * cheap, needs no long-lived connection outside the pool, and cannot miss a change across a
 * reconnect — the bound holds without a second mechanism to back it up.
 *
 * <p>The version is read <em>before</em> the refresh reads the data, so a change committed in
 * between is never lost: the next poll sees a version it has not refreshed for. A failed refresh is
 * not marked as seen and is retried on the next poll.
 */
@Service
public class ClusterCacheInvalidation {

  /** The application settings snapshot ({@link ApplicationSettingsService}). */
  public static final String APPLICATION_SETTINGS = "application-settings";

  /** The OIDC client registrations built from the provider rows. */
  public static final String OIDC_PROVIDERS = "oidc-providers";

  /** The delay #891 promises for an administrator's change to reach every instance. */
  static final Duration DOCUMENTED_BOUND = Duration.ofSeconds(5);

  private static final Logger log = LoggerFactory.getLogger(ClusterCacheInvalidation.class);

  private final CacheVersionRepository versions;
  private final Duration pollInterval;
  private final Function<String, Executor> executorFor;
  private final Clock clock;
  private final Map<String, Runnable> refreshes = new ConcurrentHashMap<>();
  private final Map<String, Long> seen = new ConcurrentHashMap<>();
  private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
  private final Map<String, ExecutorService> refreshThreads = new ConcurrentHashMap<>();
  private volatile ScheduledExecutorService poller;
  private volatile Instant lastSuccessfulPoll;
  private volatile boolean failing;

  @Autowired
  public ClusterCacheInvalidation(
      CacheVersionRepository versions,
      @Value("${qnop.cluster.invalidation-poll-interval:PT2S}") Duration pollInterval) {
    this(versions, pollInterval, null, Clock.systemUTC());
  }

  /** For tests: refreshes run on {@code executorFor} instead of one thread per cache. */
  ClusterCacheInvalidation(
      CacheVersionRepository versions,
      Duration pollInterval,
      Function<String, Executor> executorFor,
      Clock clock) {
    if (pollInterval == null || pollInterval.isZero() || pollInterval.isNegative()) {
      throw new IllegalArgumentException(
          "qnop.cluster.invalidation-poll-interval must be positive, got " + pollInterval);
    }
    if (pollInterval.compareTo(DOCUMENTED_BOUND) > 0) {
      log.warn(
          "qnop.cluster.invalidation-poll-interval is {}: changes made on another instance take"
              + " longer than the documented {} to arrive here.",
          pollInterval,
          DOCUMENTED_BOUND);
    }
    this.versions = versions;
    this.pollInterval = pollInterval;
    this.executorFor = executorFor != null ? executorFor : this::refreshThread;
    this.clock = clock;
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

  /**
   * Registers what to run when the cache has changed. Call it <em>before</em> building the cache
   * for the first time: the version read here is then no newer than what the build sees, so the
   * first poll refreshes only if something changed in between. If the version cannot be read, the
   * first poll refreshes anyway.
   */
  public void register(String cache, Runnable refresh) {
    refreshes.put(cache, refresh);
    try {
      versions.findById(cache).ifPresent(row -> seen.put(cache, row.getVersion()));
    } catch (RuntimeException e) {
      log.warn("Could not read the version of cache '{}' at start-up: {}", cache, e.toString());
    }
  }

  /** When the last poll that read the versions succeeded, or {@code null} before the first. */
  public Instant lastSuccessfulPoll() {
    return lastSuccessfulPoll;
  }

  /** Starts polling once the application is up, on a thread no job can occupy. */
  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (poller != null) {
      return;
    }
    ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(daemon("qnop-cache-invalidation"));
    long millis = pollInterval.toMillis();
    executor.scheduleWithFixedDelay(this::pollSafely, millis, millis, TimeUnit.MILLISECONDS);
    poller = executor;
  }

  @PreDestroy
  public synchronized void stop() {
    if (poller != null) {
      poller.shutdownNow();
      awaitQuietly(poller);
      poller = null;
    }
    refreshThreads.values().forEach(ExecutorService::shutdownNow);
    refreshThreads.values().forEach(ClusterCacheInvalidation::awaitQuietly);
    refreshThreads.clear();
  }

  private void pollSafely() {
    try {
      poll();
      lastSuccessfulPoll = clock.instant();
      if (failing) {
        failing = false;
        log.info("Reading cache versions works again.");
      }
    } catch (Throwable e) {
      // Throwable, not only RuntimeException: an Error escaping here would silently end the
      // scheduled polling for good. Logged loudly once per outage, then quietly until it recovers.
      if (!failing) {
        failing = true;
        log.warn(
            "Could not read cache versions; retrying every {}: {}", pollInterval, e.toString());
      } else {
        log.debug("Still cannot read cache versions: {}", e.toString());
      }
    }
  }

  /** One poll: schedules a refresh for every registered cache whose version moved. */
  void poll() {
    for (CacheVersion row : versions.findAll()) {
      String cache = row.getCacheName();
      Runnable refresh = refreshes.get(cache);
      if (refresh == null) {
        continue;
      }
      long version = row.getVersion();
      Long last = seen.get(cache);
      if (last != null && last == version) {
        continue;
      }
      if (!inFlight.add(cache)) {
        continue; // the previous refresh of this cache is still running; the next poll checks
      }
      executorFor.apply(cache).execute(() -> refresh(cache, refresh, version));
    }
  }

  private void refresh(String cache, Runnable refresh, long version) {
    try {
      refresh.run();
      seen.put(cache, version);
    } catch (Throwable e) {
      // Not marked as seen, so the next poll retries the refresh.
      log.error("Refreshing cache '{}' after an invalidation failed", cache, e);
    } finally {
      inFlight.remove(cache);
    }
  }

  private Executor refreshThread(String cache) {
    return refreshThreads.computeIfAbsent(
        cache, name -> Executors.newSingleThreadExecutor(daemon("qnop-cache-refresh-" + name)));
  }

  private static ThreadFactory daemon(String name) {
    return runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  private static void awaitQuietly(ExecutorService executor) {
    try {
      executor.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
