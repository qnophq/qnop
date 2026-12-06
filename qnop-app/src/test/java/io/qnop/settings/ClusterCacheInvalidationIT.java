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
package io.qnop.settings;

import static org.assertj.core.api.Assertions.assertThat;

import io.qnop.bootstrap.AbstractIntegrationTest;
import io.qnop.entity.OidcProvider;
import io.qnop.entity.OidcProviderType;
import io.qnop.repository.OidcProviderRepository;
import io.qnop.service.ApplicationSettingKey;
import io.qnop.service.ApplicationSettingsService;
import io.qnop.service.ClusterCacheInvalidation;
import io.qnop.service.oidc.DbClientRegistrationRepository;
import io.qnop.service.oidc.OidcProviderService;
import io.qnop.service.oidc.OidcRegistrationIds;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A change committed by another instance reaches this one within the documented bound (issue #1029,
 * ADR-0067). "Another instance" is simulated by writing the rows and bumping the version straight
 * through JDBC — exactly what that instance's transaction leaves in the shared database — rather
 * than by starting a second application context, so nothing of this instance's own after-commit
 * refresh can help. The writers' side (a setting saved, a provider created, a rollback) is checked
 * against the version row itself. Requires Docker.
 */
class ClusterCacheInvalidationIT extends AbstractIntegrationTest {

  /** The #891 acceptance criterion: every instance sees an admin change within five seconds. */
  private static final Duration BOUND = Duration.ofSeconds(5);

  @Autowired ApplicationSettingsService settings;
  @Autowired DbClientRegistrationRepository registrations;
  @Autowired OidcProviderRepository providers;
  @Autowired JdbcTemplate jdbc;
  @Autowired OidcProviderService oidcProviders;
  @Autowired ClusterCacheInvalidation invalidation;
  @Autowired PlatformTransactionManager transactions;

  private static final ApplicationSettingKey KEY = ApplicationSettingKey.GENERAL_APPLICATION_NAME;

  private UUID providerId;
  private String originalName;

  @AfterEach
  void restore() {
    if (originalName != null) {
      writeAsAnotherInstance(originalName);
    }
    if (providerId != null) {
      providers.deleteById(providerId);
    }
    bump(ClusterCacheInvalidation.APPLICATION_SETTINGS);
    bump(ClusterCacheInvalidation.OIDC_PROVIDERS);
  }

  /** Polls until the assertion holds or the bound has passed (no Awaitility on the classpath). */
  private static void within(Duration bound, Runnable assertion) throws InterruptedException {
    long deadline = System.nanoTime() + bound.toNanos();
    while (true) {
      try {
        assertion.run();
        return;
      } catch (AssertionError e) {
        if (System.nanoTime() > deadline) {
          throw e;
        }
        Thread.sleep(100);
      }
    }
  }

  /** What another instance's committed write leaves in the shared database. */
  private void writeAsAnotherInstance(String value) {
    int updated =
        jdbc.update(
            "UPDATE application_setting SET setting_value = ? WHERE setting_key = ?",
            value,
            KEY.getKey());
    if (updated == 0) {
      jdbc.update(
          "INSERT INTO application_setting (setting_key, setting_value, value_type)"
              + " VALUES (?, ?, 'STRING')",
          KEY.getKey(),
          value);
    }
  }

  private void bump(String cache) {
    jdbc.update("UPDATE cache_version SET version = version + 1 WHERE cache_name = ?", cache);
  }

  @Test
  @DisplayName("a setting another instance changed is served here within five seconds")
  void settingChangedElsewhereArrives() throws InterruptedException {
    originalName = settings.getString(KEY);
    String name = "Changed elsewhere " + UUID.randomUUID();
    writeAsAnotherInstance(name);
    // Without the version bump this instance would never know.
    bump(ClusterCacheInvalidation.APPLICATION_SETTINGS);

    within(BOUND, () -> assertThat(settings.getString(KEY)).isEqualTo(name));
  }

  private long version(String cache) {
    return jdbc.queryForObject(
        "SELECT version FROM cache_version WHERE cache_name = ?", Long.class, cache);
  }

  @Test
  @DisplayName("saving a setting marks the settings stale for every instance")
  void settingWriteBumpsTheVersion() {
    originalName = settings.getString(KEY);
    long before = version(ClusterCacheInvalidation.APPLICATION_SETTINGS);

    settings.update(Map.of(KEY.getKey(), "Written here " + UUID.randomUUID()), null);

    assertThat(version(ClusterCacheInvalidation.APPLICATION_SETTINGS)).isEqualTo(before + 1);
  }

  @Test
  @DisplayName("creating an OIDC provider marks the registrations stale for every instance")
  void providerWriteBumpsTheVersion() {
    long before = version(ClusterCacheInvalidation.OIDC_PROVIDERS);

    providerId =
        oidcProviders
            .create(
                "Bumps " + UUID.randomUUID(),
                "GITHUB",
                "gh",
                "github-test-secret",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null)
            .id();

    assertThat(version(ClusterCacheInvalidation.OIDC_PROVIDERS)).isEqualTo(before + 1);
  }

  @Test
  @DisplayName("a mark made in a transaction that rolls back is gone with it")
  void rolledBackMarkLeavesNoTrace() {
    long before = version(ClusterCacheInvalidation.APPLICATION_SETTINGS);

    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              invalidation.invalidate(ClusterCacheInvalidation.APPLICATION_SETTINGS);
              status.setRollbackOnly();
            });

    assertThat(version(ClusterCacheInvalidation.APPLICATION_SETTINGS)).isEqualTo(before);
  }

  @Test
  @DisplayName("an OIDC provider another instance disabled stops working here within five seconds")
  void providerDisabledElsewhereStops() throws InterruptedException {
    OidcProvider provider =
        new OidcProvider("Disabled elsewhere " + UUID.randomUUID(), OidcProviderType.GITHUB, "gh");
    provider.setClientSecret("github-test-secret");
    provider.setEnabled(true);
    providerId = providers.save(provider).getId();
    registrations.refresh();
    String registrationId = OidcRegistrationIds.of(providerId);
    assertThat(registrations.findByRegistrationId(registrationId)).isNotNull();

    jdbc.update("UPDATE oidc_provider SET enabled = false WHERE id = ?", providerId);
    bump(ClusterCacheInvalidation.OIDC_PROVIDERS);

    within(BOUND, () -> assertThat(registrations.findByRegistrationId(registrationId)).isNull());
  }
}
