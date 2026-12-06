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
package io.qnop.web.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.qnop.observability.metrics.AuthMeters;
import io.qnop.security.QnopProperties;
import io.qnop.service.RefreshTokenService;
import io.qnop.service.oidc.OidcLoginService;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;

/**
 * The provider's access token reaches the success handler through the callback request (issue
 * #1028) — what the GitHub e-mail fallback depends on — and leaves nothing behind afterwards.
 */
class RequestScopedOAuth2AuthorizedClientRepositoryTest {

  private final RequestScopedOAuth2AuthorizedClientRepository repository =
      new RequestScopedOAuth2AuthorizedClientRepository();

  private static OAuth2AuthorizedClient client(String registrationId, String tokenValue) {
    ClientRegistration registration =
        ClientRegistration.withRegistrationId(registrationId)
            .clientId("client")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
            .authorizationUri("https://github.com/login/oauth/authorize")
            .tokenUri("https://github.com/login/oauth/access_token")
            .build();
    OAuth2AccessToken token =
        new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER,
            tokenValue,
            Instant.now(),
            Instant.now().plusSeconds(60));
    return new OAuth2AuthorizedClient(registration, "subject", token);
  }

  @Test
  @DisplayName("what the callback saves, the same request loads; another request sees nothing")
  void scopedToTheRequest() {
    MockHttpServletRequest callback = new MockHttpServletRequest();
    OAuth2AuthorizedClient saved = client("github", "provider-token");

    repository.saveAuthorizedClient(saved, null, callback, new MockHttpServletResponse());

    OAuth2AuthorizedClient loaded = repository.loadAuthorizedClient("github", null, callback);
    assertThat(loaded).isSameAs(saved);
    assertThat(repository.<OAuth2AuthorizedClient>loadAuthorizedClient("other", null, callback))
        .isNull();
    assertThat(
            repository.<OAuth2AuthorizedClient>loadAuthorizedClient(
                "github", null, new MockHttpServletRequest()))
        .isNull();

    repository.removeAuthorizedClient("github", null, callback, new MockHttpServletResponse());
    assertThat(repository.<OAuth2AuthorizedClient>loadAuthorizedClient("github", null, callback))
        .isNull();
  }

  @Test
  @DisplayName("the success handler hands the provider token from the request to the login")
  void successHandlerReadsTheProviderToken() throws Exception {
    OidcLoginService logins = mock(OidcLoginService.class);
    QnopProperties properties = mock(QnopProperties.class, RETURNS_DEEP_STUBS);
    when(properties.auth().oidc().frontendBaseUrl()).thenReturn("");
    OidcLoginSuccessHandler handler =
        new OidcLoginSuccessHandler(
            logins,
            mock(RefreshTokenService.class),
            mock(RefreshTokenCookieFactory.class),
            repository,
            properties,
            new AuthMeters(new SimpleMeterRegistry()));
    OAuth2AuthenticationToken authentication = mock(OAuth2AuthenticationToken.class);
    when(authentication.getAuthorizedClientRegistrationId()).thenReturn("github");
    MockHttpServletRequest callback = new MockHttpServletRequest();
    repository.saveAuthorizedClient(
        client("github", "provider-token"),
        authentication,
        callback,
        new MockHttpServletResponse());
    when(logins.completeLogin(any(), any())).thenThrow(new IllegalStateException("stop here"));

    handler.onAuthenticationSuccess(callback, new MockHttpServletResponse(), authentication);

    verify(logins).completeLogin(eq(authentication), eq("provider-token"));
  }
}
