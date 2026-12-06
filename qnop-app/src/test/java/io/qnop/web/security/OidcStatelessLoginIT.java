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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import io.qnop.bootstrap.AbstractIntegrationTest;
import io.qnop.entity.OidcProvider;
import io.qnop.entity.OidcProviderType;
import io.qnop.repository.OidcProviderRepository;
import io.qnop.service.oidc.DbClientRegistrationRepository;
import io.qnop.service.oidc.OidcRegistrationIds;
import jakarta.servlet.http.Cookie;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The OIDC login handshake keeps no server-side state (issue #1028, ADR-0067): starting a login
 * creates no session and hands the authorization request to the browser in the sealed cookie, so
 * the IdP's callback may land on any instance. Requires Docker.
 */
@AutoConfigureMockMvc
class OidcStatelessLoginIT extends AbstractIntegrationTest {

  @Autowired MockMvc mockMvc;
  @Autowired OidcProviderRepository providers;
  @Autowired DbClientRegistrationRepository registrations;

  private UUID providerId;

  @BeforeEach
  void addProvider() {
    // GitHub needs no discovery, so the registration builds without network access.
    OidcProvider provider =
        new OidcProvider("Stateless login " + UUID.randomUUID(), OidcProviderType.GITHUB, "gh");
    provider.setClientSecret("github-test-secret");
    provider.setEnabled(true);
    providerId = providers.save(provider).getId();
    registrations.refresh();
  }

  @AfterEach
  void removeProvider() {
    providers.deleteById(providerId);
    registrations.refresh();
  }

  @Test
  @DisplayName("starting a login creates no session and sets the sealed request cookie")
  void startingALoginIsStateless() throws Exception {
    String registrationId = OidcRegistrationIds.of(providerId);

    MvcResult result =
        mockMvc.perform(get("/oauth2/authorization/{id}", registrationId)).andReturn();

    assertThat(result.getResponse().getStatus()).isEqualTo(302);
    assertThat(result.getResponse().getRedirectedUrl())
        .startsWith("https://github.com/login/oauth/authorize");
    assertThat(result.getRequest().getSession(false)).isNull();
    Cookie cookie =
        result.getResponse().getCookie(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME);
    assertThat(cookie).isNotNull();
    assertThat(cookie.getPath()).isEqualTo(CookieOAuth2AuthorizationRequestRepository.COOKIE_PATH);
    assertThat(cookie.isHttpOnly()).isTrue();
  }

  @Test
  @DisplayName("the callback finds the request in the cookie alone, then deletes the cookie")
  void callbackReadsTheCookie() throws Exception {
    String registrationId = OidcRegistrationIds.of(providerId);
    MvcResult started =
        mockMvc.perform(get("/oauth2/authorization/{id}", registrationId)).andReturn();
    Cookie cookie =
        started.getResponse().getCookie(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME);
    // The redirect carries the state URL-encoded (it is Base64 with '=' padding).
    String state =
        URLDecoder.decode(
            UriComponentsBuilder.fromUriString(started.getResponse().getRedirectedUrl())
                .build()
                .getQueryParams()
                .getFirst("state"),
            StandardCharsets.UTF_8);

    // A fresh request with nothing but the cookie — as on another instance — answering the way an
    // IdP does when the user declines. The filter must find the stored request (the state
    // matches) and consume the cookie before it looks at the error, and nothing goes out to
    // the provider, because there is no code to exchange.
    MvcResult callback =
        mockMvc
            .perform(
                get("/login/oauth2/code/{id}", registrationId)
                    .cookie(cookie)
                    .param("error", "access_denied")
                    .param("state", state))
            .andReturn();

    assertThat(callback.getResponse().getRedirectedUrl()).isEqualTo("/login?error");
    assertThat(callback.getRequest().getSession(false)).isNull();
    assertThat(callback.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
        .anySatisfy(
            header ->
                assertThat(header)
                    .startsWith(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME + "=;")
                    .contains("Max-Age=0"));
    assertThat(callback.getResponse().getCookie(RefreshTokenCookieFactory.COOKIE_NAME)).isNull();
  }
}
