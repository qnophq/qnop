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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.qnop.entity.ApplicationSetting;
import io.qnop.repository.ApplicationSettingRepository;
import io.qnop.repository.AuditEventRepository;
import io.qnop.service.limits.FeatureToggleProperties;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The reload after another instance's change (issue #1029): listeners — the mail sender among them
 * — hear about exactly the keys whose value changed, and nothing when nothing did.
 */
class ApplicationSettingsReloadTest {

  private final ApplicationSettingRepository repository = mock(ApplicationSettingRepository.class);
  private final SettingsChangeListener listener = mock(SettingsChangeListener.class);
  private final ApplicationSettingsService settings =
      new ApplicationSettingsService(
          repository,
          mock(TextEncryptor.class),
          mock(ConfigurationKeyRedactor.class),
          List.of(listener),
          mock(PlatformTransactionManager.class),
          mock(FeatureToggleProperties.class),
          mock(AuditEventRepository.class),
          mock(ClusterCacheInvalidation.class));

  private static ApplicationSetting row(ApplicationSettingKey key, String value) {
    return new ApplicationSetting(key.getKey(), value, key.getType());
  }

  @Test
  @DisplayName("listeners hear exactly the keys another instance changed")
  void notifiesTheChangedKeysOnly() {
    when(repository.findAll())
        .thenReturn(List.of(row(ApplicationSettingKey.GENERAL_APPLICATION_NAME, "before")));
    settings.reload();
    when(repository.findAll())
        .thenReturn(List.of(row(ApplicationSettingKey.GENERAL_APPLICATION_NAME, "after")));

    settings.reloadChanged();

    assertThat(settings.getString(ApplicationSettingKey.GENERAL_APPLICATION_NAME))
        .isEqualTo("after");
    verify(listener).onSettingsChanged(Set.of(ApplicationSettingKey.GENERAL_APPLICATION_NAME));
  }

  @Test
  @DisplayName("a reload that finds nothing new notifies nobody (the writer's own repeat)")
  void unchangedNotifiesNobody() {
    when(repository.findAll())
        .thenReturn(List.of(row(ApplicationSettingKey.GENERAL_APPLICATION_NAME, "same")));
    settings.reload();

    settings.reloadChanged();

    verify(listener, never()).onSettingsChanged(org.mockito.ArgumentMatchers.any());
  }

  @Test
  @DisplayName("a fresh read takes the stored row, or the default when there is none")
  void freshReadUsesRowOrDefault() {
    when(repository.findById(ApplicationSettingKey.REVIEW_PURGE_ARCHIVED_AFTER_DAYS.getKey()))
        .thenReturn(Optional.of(row(ApplicationSettingKey.REVIEW_PURGE_ARCHIVED_AFTER_DAYS, "0")));
    assertThat(settings.getIntegerFresh(ApplicationSettingKey.REVIEW_PURGE_ARCHIVED_AFTER_DAYS))
        .isZero();

    when(repository.findById(ApplicationSettingKey.REVIEW_PURGE_ARCHIVED_AFTER_DAYS.getKey()))
        .thenReturn(Optional.empty());
    assertThat(settings.getIntegerFresh(ApplicationSettingKey.REVIEW_PURGE_ARCHIVED_AFTER_DAYS))
        .isEqualTo(180);
  }
}
