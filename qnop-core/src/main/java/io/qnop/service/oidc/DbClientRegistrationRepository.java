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

import io.qnop.entity.OidcProvider;
import io.qnop.service.ClusterCacheInvalidation;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Spring Security {@link ClientRegistrationRepository} backed by the {@code oidc_provider} table
 * (issue #21). One {@link ClientRegistration} is built per {@code enabled} row, keyed by the
 * provider's UUID ({@link OidcRegistrationIds}). The cache is rebuilt on demand via {@link
 * #refresh()} (called by {@code OidcProviderService} after any change), so providers come and go
 * without a restart. Build failures (e.g. an unreachable issuer for discovery) are logged and the
 * provider is skipped rather than failing the whole refresh.
 *
 * <p>A provider whose client secret is stored but cannot be decrypted with any configured key
 * (issue #927 — it reads as {@code null}) is skipped with a clear log line, rather than registered
 * without a secret and left to fail at the identity provider's token endpoint.
 */
@Component
public class DbClientRegistrationRepository
    implements ClientRegistrationRepository, Iterable<ClientRegistration> {

  private static final String REDIRECT_URI = "{baseUrl}/login/oauth2/code/{registrationId}";
  private static final String GOOGLE_ISSUER = "https://accounts.google.com";
  private static final Logger log = LoggerFactory.getLogger(DbClientRegistrationRepository.class);

  private final io.qnop.repository.OidcProviderRepository providers;
  private final OidcSsrfPolicy ssrfPolicy;
  private final OidcDiscoveryClient discovery;
  private final ClusterCacheInvalidation invalidation;
  private final AtomicReference<Map<String, ClientRegistration>> cache =
      new AtomicReference<>(Map.of());

  public DbClientRegistrationRepository(
      io.qnop.repository.OidcProviderRepository providers,
      OidcSsrfPolicy ssrfPolicy,
      OidcDiscoveryClient discovery,
      ClusterCacheInvalidation invalidation) {
    this.providers = providers;
    this.ssrfPolicy = ssrfPolicy;
    this.discovery = discovery;
    this.invalidation = invalidation;
  }

  @PostConstruct
  public void init() {
    refresh();
    // Other instances' provider changes (issue #1029): a disabled provider or a rotated client
    // secret must stop working everywhere, not only on the instance that saved it.
    invalidation.onInvalidation(ClusterCacheInvalidation.OIDC_PROVIDERS, this::refresh);
  }

  /** Marks the registrations stale on every instance, in the transaction of the change. */
  @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
  public void markProvidersChanged(OidcProvidersChangedEvent event) {
    invalidation.invalidate(ClusterCacheInvalidation.OIDC_PROVIDERS);
  }

  /** Rebuilds this instance's cache at once after its own change has committed (issue #21). */
  @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
  public void onProvidersChanged(OidcProvidersChangedEvent event) {
    refresh();
  }

  @Override
  public ClientRegistration findByRegistrationId(String registrationId) {
    return cache.get().get(registrationId);
  }

  @Override
  public java.util.Iterator<ClientRegistration> iterator() {
    return cache.get().values().iterator();
  }

  /** Rebuilds the registration cache from the enabled provider rows. */
  @Transactional(readOnly = true)
  public void refresh() {
    Map<String, ClientRegistration> built = new LinkedHashMap<>();
    Set<UUID> withStoredSecret = null;
    for (OidcProvider provider : providers.findAll()) {
      if (!provider.isEnabled()) {
        continue;
      }
      String registrationId = OidcRegistrationIds.of(provider.getId());
      if (provider.getClientSecret() == null) {
        if (withStoredSecret == null) {
          withStoredSecret = storedSecretIds();
        }
        if (withStoredSecret.contains(provider.getId())) {
          log.error(
              "Skipping OIDC provider {} (registrationId={}): its stored client secret cannot be"
                  + " decrypted with any configured encryption key. Restore that key as"
                  + " qnop.auth.encryption-key-previous or enter the client secret again.",
              provider.getName(),
              registrationId);
          continue;
        }
      }
      try {
        built.put(registrationId, buildRegistration(provider, registrationId));
      } catch (RuntimeException e) {
        log.warn(
            "Skipping OIDC provider {} (registrationId={}): {}",
            provider.getName(),
            registrationId,
            e.getMessage());
      }
    }
    cache.set(Map.copyOf(built));
  }

  /** Providers whose client-secret column holds a value, read raw (bypassing decryption). */
  private Set<UUID> storedSecretIds() {
    return providers.findStoredClientSecrets().stream()
        .map(io.qnop.repository.OidcProviderRepository.StoredClientSecret::getId)
        .collect(Collectors.toUnmodifiableSet());
  }

  private ClientRegistration buildRegistration(OidcProvider provider, String registrationId) {
    // Re-validate the stored URIs against the SSRF policy at use time, not only when the operator
    // saved them (issue #168): discovery (OidcDiscoveryClient) and the OAuth2 endpoints below issue
    // outbound requests, so a row whose URI is internal — e.g. via a policy change or a direct DB
    // edit — must be blocked here too. A violation throws, and refresh() logs and skips the row.
    validateOutboundUris(provider);
    ClientRegistration.Builder builder =
        switch (provider.getProviderType()) {
          case OIDC -> discovery.fromIssuer(requireIssuer(provider)).registrationId(registrationId);
          case GOOGLE -> discovery.fromIssuer(GOOGLE_ISSUER).registrationId(registrationId);
          case GITHUB ->
              ClientRegistration.withRegistrationId(registrationId)
                  .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                  .authorizationUri("https://github.com/login/oauth/authorize")
                  .tokenUri("https://github.com/login/oauth/access_token")
                  .userInfoUri("https://api.github.com/user")
                  .userNameAttributeName("id");
          case FACEBOOK ->
              ClientRegistration.withRegistrationId(registrationId)
                  .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                  .authorizationUri("https://www.facebook.com/v18.0/dialog/oauth")
                  .tokenUri("https://graph.facebook.com/v18.0/oauth/access_token")
                  .userInfoUri("https://graph.facebook.com/me?fields=id,name,email")
                  .userNameAttributeName("id");
          case OAUTH2 ->
              ClientRegistration.withRegistrationId(registrationId)
                  .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                  .authorizationUri(require(provider.getAuthorizationUri(), "authorizationUri"))
                  .tokenUri(require(provider.getTokenUri(), "tokenUri"))
                  .userInfoUri(require(provider.getUserInfoUri(), "userInfoUri"))
                  .jwkSetUri(provider.getJwkSetUri())
                  .userNameAttributeName(orDefault(provider.getUserNameAttribute(), "sub"));
        };
    return builder
        .clientId(provider.getClientId())
        .clientSecret(provider.getClientSecret())
        .redirectUri(REDIRECT_URI)
        .scope(scopes(provider))
        .build();
  }

  /**
   * Re-applies the {@link OidcSsrfPolicy} to the URIs this provider will fetch, mirroring the
   * write-time validation in {@code OidcProviderService}. The hosted providers (Google/GitHub/
   * Facebook) use hard-coded public endpoints and need no check.
   */
  private void validateOutboundUris(OidcProvider provider) {
    switch (provider.getProviderType()) {
      case OIDC -> ssrfPolicy.requirePublicHttpUri(provider.getIssuerUri(), "issuerUri", true);
      case OAUTH2 -> {
        ssrfPolicy.requirePublicHttpUri(provider.getAuthorizationUri(), "authorizationUri", true);
        ssrfPolicy.requirePublicHttpUri(provider.getTokenUri(), "tokenUri", true);
        ssrfPolicy.requirePublicHttpUri(provider.getUserInfoUri(), "userInfoUri", true);
        ssrfPolicy.requirePublicHttpUri(provider.getJwkSetUri(), "jwkSetUri", false);
      }
      default -> {
        // GOOGLE/GITHUB/FACEBOOK: hard-coded public endpoints, nothing operator-supplied to fetch.
      }
    }
  }

  private static List<String> scopes(OidcProvider provider) {
    return switch (provider.getProviderType()) {
      case GITHUB -> List.of("read:user", "user:email");
      case FACEBOOK -> List.of("public_profile", "email");
      default -> {
        String configured = provider.getScope();
        if (configured == null || configured.isBlank()) {
          yield List.of("openid", "email", "profile");
        }
        List<String> parsed = new ArrayList<>(Arrays.asList(configured.trim().split("\\s+")));
        yield parsed;
      }
    };
  }

  private static String requireIssuer(OidcProvider provider) {
    return require(provider.getIssuerUri(), "issuerUri");
  }

  private static String require(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(field + " is required");
    }
    return value.trim();
  }

  private static String orDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }
}
