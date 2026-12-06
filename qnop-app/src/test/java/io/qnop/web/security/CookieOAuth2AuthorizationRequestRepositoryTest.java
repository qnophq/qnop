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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.qnop.security.JwtKeyService;
import io.qnop.security.QnopProperties;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

/**
 * The OIDC authorization request survives the round trip to the IdP in a sealed cookie, so the
 * callback can land on any instance (issue #1028, ADR-0067), and nothing a client sends instead of
 * that cookie is accepted.
 */
class CookieOAuth2AuthorizationRequestRepositoryTest {

  private static final Instant NOW = Instant.parse("2026-12-06T12:00:00Z");
  private static final String SECRET = "cookie-repository-test-secret-0123456789abc";

  private static CookieOAuth2AuthorizationRequestRepository repository(String secret, Instant now) {
    QnopProperties properties =
        new QnopProperties(
            new QnopProperties.Auth(
                secret,
                "unit-test-encryption-key-0123456789",
                "0123456789abcdef",
                Duration.ofMinutes(15),
                Duration.ofDays(7),
                "qnop",
                Boolean.TRUE,
                null),
            new QnopProperties.Cors(null));
    return new CookieOAuth2AuthorizationRequestRepository(
        new JwtKeyService(properties), properties, Clock.fixed(now, ZoneOffset.UTC));
  }

  private static OAuth2AuthorizationRequest authorizationRequest() {
    return OAuth2AuthorizationRequest.authorizationCode()
        .authorizationUri("https://idp.example.com/authorize")
        .clientId("qnop-client")
        .redirectUri("https://qnop.example.com/login/oauth2/code/abc")
        .scopes(Set.of("openid", "email"))
        .state("state-123")
        .additionalParameters(
            Map.of("nonce", "hashed-nonce", "code_challenge", "challenge", "prompt", "login"))
        .attributes(
            Map.of("registration_id", "abc", "nonce", "raw-nonce", "code_verifier", "verifier"))
        .authorizationRequestUri("https://idp.example.com/authorize?state=state-123")
        .build();
  }

  /** The cookie a browser would send back: the value of the Set-Cookie the save wrote. */
  private static Cookie savedCookie(MockHttpServletResponse response) {
    String header = response.getHeader(HttpHeaders.SET_COOKIE);
    assertThat(header).isNotNull();
    String value = header.substring(header.indexOf('=') + 1, header.indexOf(';'));
    return new Cookie(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME, value);
  }

  private static MockHttpServletRequest callback(Cookie cookie, String state) {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/login/oauth2/code/abc");
    if (cookie != null) {
      request.setCookies(cookie);
    }
    if (state != null) {
      request.setParameter("state", state);
    }
    return request;
  }

  private static Cookie save(CookieOAuth2AuthorizationRequestRepository repository) {
    MockHttpServletResponse response = new MockHttpServletResponse();
    repository.saveAuthorizationRequest(
        authorizationRequest(), new MockHttpServletRequest(), response);
    return savedCookie(response);
  }

  @Test
  @DisplayName("a login started on one instance completes on another with the same secret")
  void roundTripsAcrossInstances() {
    Cookie cookie = save(repository(SECRET, NOW));

    OAuth2AuthorizationRequest loaded =
        repository(SECRET, NOW.plusSeconds(30))
            .loadAuthorizationRequest(callback(cookie, "state-123"));

    OAuth2AuthorizationRequest expected = authorizationRequest();
    assertThat(loaded).isNotNull();
    assertThat(loaded.getState()).isEqualTo(expected.getState());
    assertThat(loaded.getClientId()).isEqualTo(expected.getClientId());
    assertThat(loaded.getRedirectUri()).isEqualTo(expected.getRedirectUri());
    assertThat(loaded.getAuthorizationUri()).isEqualTo(expected.getAuthorizationUri());
    assertThat(loaded.getScopes()).isEqualTo(expected.getScopes());
    assertThat(loaded.getAdditionalParameters()).isEqualTo(expected.getAdditionalParameters());
    assertThat(loaded.getAttributes()).isEqualTo(expected.getAttributes());
    assertThat(loaded.getAuthorizationRequestUri())
        .isEqualTo(expected.getAuthorizationRequestUri());
  }

  @Test
  @DisplayName(
      "the cookie is HttpOnly, Secure, SameSite=Lax, short-lived and sent to the callback only")
  void cookieAttributes() {
    MockHttpServletResponse response = new MockHttpServletResponse();
    repository(SECRET, NOW)
        .saveAuthorizationRequest(authorizationRequest(), new MockHttpServletRequest(), response);

    String header = response.getHeader(HttpHeaders.SET_COOKIE);
    assertThat(header)
        .contains("Path=/login/oauth2/code/")
        .contains("Max-Age=300")
        .contains("HttpOnly")
        .contains("Secure")
        .contains("SameSite=Lax");
    // The verifier and the nonce are not readable from the cookie.
    assertThat(header).doesNotContain("verifier").doesNotContain("raw-nonce");
  }

  @Test
  @DisplayName("an expired cookie is ignored")
  void expiredIsIgnored() {
    Cookie cookie = save(repository(SECRET, NOW));

    assertThat(
            repository(SECRET, NOW.plus(CookieOAuth2AuthorizationRequestRepository.LIFETIME))
                .loadAuthorizationRequest(callback(cookie, "state-123")))
        .isNull();
  }

  @Test
  @DisplayName("a cookie sealed with another deployment's secret is ignored")
  void foreignKeyIsIgnored() {
    Cookie cookie = save(repository("another-deployments-secret-0123456789abcdef", NOW));

    assertThat(repository(SECRET, NOW).loadAuthorizationRequest(callback(cookie, "state-123")))
        .isNull();
  }

  @Test
  @DisplayName("a tampered cookie is ignored")
  void tamperedIsIgnored() {
    Cookie cookie = save(repository(SECRET, NOW));
    byte[] raw = Base64.getUrlDecoder().decode(cookie.getValue());
    raw[raw.length - 1] ^= 0x01;
    Cookie tampered =
        new Cookie(
            CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME,
            Base64.getUrlEncoder().withoutPadding().encodeToString(raw));

    assertThat(repository(SECRET, NOW).loadAuthorizationRequest(callback(tampered, "state-123")))
        .isNull();
  }

  @Test
  @DisplayName("garbage, a missing cookie, a missing or a different state all mean no request")
  void noMatchingRequest() {
    CookieOAuth2AuthorizationRequestRepository repository = repository(SECRET, NOW);
    Cookie cookie = save(repository);
    Cookie garbage =
        new Cookie(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME, "not!base64");

    assertThat(repository.loadAuthorizationRequest(callback(garbage, "state-123"))).isNull();
    assertThat(repository.loadAuthorizationRequest(callback(null, "state-123"))).isNull();
    assertThat(repository.loadAuthorizationRequest(callback(cookie, null))).isNull();
    assertThat(repository.loadAuthorizationRequest(callback(cookie, "other-state"))).isNull();
  }

  @Test
  @DisplayName("a second cookie of the same name (planted or stale) does not hide the matching one")
  void duplicateNameDoesNotHideTheMatchingCookie() {
    CookieOAuth2AuthorizationRequestRepository repository = repository(SECRET, NOW);
    Cookie real = save(repository);
    Cookie planted = new Cookie(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME, "junk");
    MockHttpServletRequest request = callback(null, "state-123");
    request.setCookies(planted, real);

    assertThat(repository.loadAuthorizationRequest(request)).isNotNull();
  }

  @Test
  @DisplayName("consuming the request deletes the cookie")
  void removeDeletesTheCookie() {
    CookieOAuth2AuthorizationRequestRepository repository = repository(SECRET, NOW);
    Cookie cookie = save(repository);
    MockHttpServletResponse response = new MockHttpServletResponse();

    OAuth2AuthorizationRequest removed =
        repository.removeAuthorizationRequest(callback(cookie, "state-123"), response);

    assertThat(removed).isNotNull();
    List<String> headers = response.getHeaders(HttpHeaders.SET_COOKIE);
    assertThat(headers).hasSize(1);
    assertThat(headers.get(0))
        .startsWith(CookieOAuth2AuthorizationRequestRepository.COOKIE_NAME + "=;")
        .contains("Max-Age=0")
        .contains("Path=/login/oauth2/code/");
  }

  @Test
  @DisplayName("a value that would not survive the round trip unchanged is refused, not altered")
  void nonStringValuesAreRefused() {
    OAuth2AuthorizationRequest request =
        OAuth2AuthorizationRequest.from(authorizationRequest())
            .attributes(attributes -> attributes.put("number", 42))
            .build();

    assertThatThrownBy(
            () ->
                repository(SECRET, NOW)
                    .saveAuthorizationRequest(
                        request, new MockHttpServletRequest(), new MockHttpServletResponse()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("number");
  }

  @Test
  @DisplayName("saving null deletes the cookie")
  void savingNullClears() {
    MockHttpServletResponse response = new MockHttpServletResponse();
    repository(SECRET, NOW).saveAuthorizationRequest(null, new MockHttpServletRequest(), response);

    assertThat(response.getHeader(HttpHeaders.SET_COOKIE)).contains("Max-Age=0");
  }
}
