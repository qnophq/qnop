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
package io.qnop.service.oidc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.qnop.entity.OidcProvider;
import io.qnop.entity.OidcProviderType;
import io.qnop.repository.OidcProviderRepository;
import io.qnop.service.ClusterCacheInvalidation;
import io.qnop.service.http.HttpClientProperties;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Unit tests for the SSRF re-validation in {@link DbClientRegistrationRepository#refresh()} (issue
 * #168): a stored provider whose issuer/endpoint resolves to a private/loopback/metadata host must
 * be blocked at use time and skipped, with no outbound discovery fetch attempted.
 */
class DbClientRegistrationRepositoryTest {

  private final OidcProviderRepository providers = mock(OidcProviderRepository.class);
  private final OidcSsrfPolicy denyPrivate = new OidcSsrfPolicy(false);
  private final DbClientRegistrationRepository repository =
      new DbClientRegistrationRepository(
          providers,
          denyPrivate,
          new OidcDiscoveryClient(
              new OidcHttpTransport(
                  denyPrivate, new HttpClientProperties(null, null, null, null, null, null))),
          mock(ClusterCacheInvalidation.class));

  @Test
  @DisplayName(
      "skips an enabled OIDC provider whose stored issuer targets a metadata/internal host")
  void skipsProviderWithBlockedIssuerOnRefresh() {
    OidcProvider internal = enabledOidcProvider("http://169.254.169.254/.well-known");
    when(providers.findAll()).thenReturn(List.of(internal));

    repository.refresh();

    // Blocked by the SSRF policy before any discovery fetch → not in the cache.
    assertThat(repository.findByRegistrationId(OidcRegistrationIds.of(internal.getId()))).isNull();
    assertThat(repository).isEmpty();
  }

  @Test
  @DisplayName("skips an enabled OIDC provider whose stored issuer is localhost")
  void skipsProviderWithLocalhostIssuerOnRefresh() {
    OidcProvider internal = enabledOidcProvider("https://localhost:8443/realms/internal");
    when(providers.findAll()).thenReturn(List.of(internal));

    repository.refresh();

    assertThat(repository).isEmpty();
  }

  @Test
  @DisplayName("skips a provider whose stored client secret cannot be decrypted (issue #927)")
  void skipsProviderWithUnreadableSecret() {
    OidcProvider github = enabledGithubProvider(null);
    when(providers.findAll()).thenReturn(List.of(github));
    when(providers.findStoredClientSecrets()).thenReturn(List.of(stored(github.getId())));

    repository.refresh();

    assertThat(repository).isEmpty();
  }

  @Test
  @DisplayName("registers a provider that simply has no client secret")
  void registersProviderWithoutSecret() {
    OidcProvider github = enabledGithubProvider(null);
    when(providers.findAll()).thenReturn(List.of(github));
    when(providers.findStoredClientSecrets()).thenReturn(List.of());

    repository.refresh();

    assertThat(repository.findByRegistrationId(OidcRegistrationIds.of(github.getId()))).isNotNull();
  }

  @Test
  @DisplayName("a failed rebuild keeps an unchanged provider's registration (issue #1029)")
  void failedRebuildKeepsUnchangedRegistration() {
    OidcProvider github = enabledGithubProvider("secret");
    ReflectionTestUtils.setField(github, "updatedAt", Instant.parse("2026-12-01T10:00:00Z"));
    when(providers.findAll()).thenReturn(List.of(github));
    repository.refresh();
    String id = OidcRegistrationIds.of(github.getId());
    ClientRegistration before = repository.findByRegistrationId(id);
    assertThat(before).isNotNull();

    // The same row, but building it fails this time (as a discovery timeout would).
    ReflectionTestUtils.setField(github, "clientId", null);
    repository.refresh();

    assertThat(repository.findByRegistrationId(id)).isSameAs(before);
  }

  @Test
  @DisplayName("a failed rebuild of a changed provider drops its registration, as before")
  void failedRebuildOfChangedProviderDrops() {
    OidcProvider github = enabledGithubProvider("secret");
    ReflectionTestUtils.setField(github, "updatedAt", Instant.parse("2026-12-01T10:00:00Z"));
    when(providers.findAll()).thenReturn(List.of(github));
    repository.refresh();

    ReflectionTestUtils.setField(github, "clientId", null);
    ReflectionTestUtils.setField(github, "updatedAt", Instant.parse("2026-12-01T10:05:00Z"));
    repository.refresh();

    assertThat(repository.findByRegistrationId(OidcRegistrationIds.of(github.getId()))).isNull();
  }

  private static OidcProviderRepository.StoredClientSecret stored(UUID id) {
    return new OidcProviderRepository.StoredClientSecret() {
      @Override
      public UUID getId() {
        return id;
      }

      @Override
      public String getName() {
        return "github";
      }

      @Override
      public String getCiphertext() {
        return "v2:00000000:AAAA";
      }
    };
  }

  private static OidcProvider enabledGithubProvider(String secret) {
    OidcProvider provider = new OidcProvider("github", OidcProviderType.GITHUB, "client-id");
    ReflectionTestUtils.setField(provider, "id", UUID.randomUUID());
    provider.setEnabled(true);
    provider.setClientSecret(secret);
    return provider;
  }

  private static OidcProvider enabledOidcProvider(String issuerUri) {
    OidcProvider provider = new OidcProvider("internal", OidcProviderType.OIDC, "client-id");
    // The id is Hibernate-assigned at persist time; set it here so OidcRegistrationIds.of works.
    ReflectionTestUtils.setField(provider, "id", UUID.randomUUID());
    provider.setEnabled(true);
    provider.setClientSecret("secret");
    provider.setIssuerUri(issuerUri);
    return provider;
  }
}
