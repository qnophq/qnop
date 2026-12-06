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

import io.qnop.security.JwtKeyService;
import io.qnop.security.QnopProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Keeps the in-flight OIDC/OAuth2 authorization request — {@code state}, the {@code nonce} and the
 * PKCE verifier — in an encrypted cookie instead of an {@code HttpSession} (issue #1028, ADR-0067).
 * The IdP's callback can then land on any instance: nothing about the login lives in one server's
 * memory.
 *
 * <p>The cookie is sealed with AES-256-GCM under a key derived from {@code qnop.auth.jwt-secret}
 * (HKDF, ADR-0022), so a client can neither read the verifier nor alter any field; a tampered,
 * foreign or truncated value decrypts to nothing and the callback fails like one without a stored
 * request. It lives five minutes, is {@code HttpOnly}, {@code Secure} (as configured for the
 * refresh cookie), sent only to the callback path, and deleted when the callback consumes it.
 * {@code SameSite=Lax}, not {@code Strict}: the callback is a top-level navigation from the IdP's
 * site, on which a {@code Strict} cookie would not be sent.
 *
 * <p>Like Spring's session-backed default, one login can be in flight per browser: starting a
 * second one replaces the first, whose callback then fails the {@code state} check.
 *
 * <p>A copied cookie stays valid until it expires; there is no server-side record to cross off.
 * That is the price of keeping no state, and it buys an attacker nothing: the cookie only matches a
 * callback that carries its {@code state}, and completing that callback needs the IdP's single-use
 * authorization code, bound to the PKCE verifier in the cookie and to the browser that was sent to
 * the IdP. Should a sibling host plant a second cookie of the same name, every candidate is tried
 * and the one whose {@code state} matches wins.
 */
@Component
public class CookieOAuth2AuthorizationRequestRepository
    implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

  static final String COOKIE_NAME = "qnop_oidc_request";
  static final String COOKIE_PATH = "/login/oauth2/code/";
  static final Duration LIFETIME = Duration.ofMinutes(5);

  private static final Logger log =
      LoggerFactory.getLogger(CookieOAuth2AuthorizationRequestRepository.class);
  private static final String KEY_PURPOSE = "oidc-authorization-request-cookie";
  private static final String CIPHER = "AES/GCM/NoPadding";
  private static final int IV_LENGTH = 12;
  private static final int TAG_BITS = 128;
  private static final int VERSION = 1;
  private static final byte[] ASSOCIATED_DATA =
      (COOKIE_NAME + ":v" + VERSION).getBytes(StandardCharsets.US_ASCII);

  /** Above this, a browser may drop the cookie (4096 bytes for name, value and attributes). */
  static final int SIZE_WARNING_THRESHOLD = 3800;

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

  private final SecretKey key;
  private final boolean secure;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  @Autowired
  public CookieOAuth2AuthorizationRequestRepository(JwtKeyService keys, QnopProperties properties) {
    this(keys, properties, Clock.systemUTC());
  }

  CookieOAuth2AuthorizationRequestRepository(
      JwtKeyService keys, QnopProperties properties, Clock clock) {
    this.key = new SecretKeySpec(keys.deriveKey(KEY_PURPOSE).getEncoded(), "AES");
    this.secure = Boolean.TRUE.equals(properties.auth().cookieSecure());
    this.clock = clock;
  }

  @Override
  public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
    String state = request.getParameter(OAuth2ParameterNames.STATE);
    if (state == null) {
      return null;
    }
    Cookie[] cookies = request.getCookies();
    if (cookies == null) {
      return null;
    }
    for (Cookie cookie : cookies) {
      if (!COOKIE_NAME.equals(cookie.getName())) {
        continue;
      }
      Map<String, Object> fields = open(cookie.getValue());
      OAuth2AuthorizationRequest stored = fields == null ? null : fromMap(fields);
      if (stored != null && state.equals(stored.getState())) {
        return stored;
      }
    }
    return null;
  }

  @Override
  public void saveAuthorizationRequest(
      OAuth2AuthorizationRequest authorizationRequest,
      HttpServletRequest request,
      HttpServletResponse response) {
    if (authorizationRequest == null) {
      clear(response);
      return;
    }
    String value = seal(toMap(authorizationRequest));
    String header = cookie(value, LIFETIME).toString();
    if (header.length() > SIZE_WARNING_THRESHOLD) {
      // The browser may silently drop it, and the callback would then fail with a bare
      // authorization_request_not_found. Say why here, where the cause is visible.
      log.warn(
          "The OAuth2 authorization-request cookie is {} bytes; browsers may drop cookies over"
              + " 4096 bytes and the login would fail. Check the provider's scopes and"
              + " authorization URL.",
          header.length());
    }
    response.addHeader(HttpHeaders.SET_COOKIE, header);
  }

  @Override
  public OAuth2AuthorizationRequest removeAuthorizationRequest(
      HttpServletRequest request, HttpServletResponse response) {
    OAuth2AuthorizationRequest stored = loadAuthorizationRequest(request);
    if (stored != null) {
      clear(response);
    }
    return stored;
  }

  private void clear(HttpServletResponse response) {
    response.addHeader(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString());
  }

  private ResponseCookie cookie(String value, Duration maxAge) {
    return ResponseCookie.from(COOKIE_NAME, value)
        .path(COOKIE_PATH)
        .httpOnly(true)
        .secure(secure)
        .sameSite("Lax")
        .maxAge(maxAge)
        .build();
  }

  // ---- serialisation ---------------------------------------------------------------------

  private Map<String, Object> toMap(OAuth2AuthorizationRequest request) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("v", VERSION);
    fields.put("exp", clock.instant().plus(LIFETIME).getEpochSecond());
    fields.put("authorizationUri", request.getAuthorizationUri());
    fields.put("clientId", request.getClientId());
    fields.put("redirectUri", request.getRedirectUri());
    fields.put("scopes", List.copyOf(request.getScopes()));
    fields.put("state", request.getState());
    fields.put(
        "additionalParameters", strings("additionalParameters", request.getAdditionalParameters()));
    fields.put("attributes", strings("attributes", request.getAttributes()));
    fields.put("authorizationRequestUri", request.getAuthorizationRequestUri());
    return fields;
  }

  /**
   * Every value Spring Security and qnop's resolver put here (nonce, PKCE challenge and verifier,
   * registration id, prompt) is a string; anything else would not survive the round trip unchanged,
   * so it is refused rather than silently altered.
   */
  private static Map<String, String> strings(String what, Map<String, Object> values) {
    Map<String, String> result = new LinkedHashMap<>();
    values.forEach(
        (name, value) -> {
          if (!(value instanceof String text)) {
            throw new IllegalStateException(
                "Cannot store a non-string OAuth2 " + what + " entry '" + name + "' in a cookie");
          }
          result.put(name, text);
        });
    return result;
  }

  @SuppressWarnings("unchecked")
  private OAuth2AuthorizationRequest fromMap(Map<String, Object> fields) {
    if (!Integer.valueOf(VERSION).equals(fields.get("v"))) {
      return null;
    }
    Object exp = fields.get("exp");
    if (!(exp instanceof Number expiry)
        || !clock.instant().isBefore(Instant.ofEpochSecond(expiry.longValue()))) {
      return null;
    }
    return OAuth2AuthorizationRequest.authorizationCode()
        .authorizationUri((String) fields.get("authorizationUri"))
        .clientId((String) fields.get("clientId"))
        .redirectUri((String) fields.get("redirectUri"))
        .scopes(new LinkedHashSet<>((List<String>) fields.get("scopes")))
        .state((String) fields.get("state"))
        .additionalParameters(
            new LinkedHashMap<>((Map<String, Object>) fields.get("additionalParameters")))
        .attributes(new LinkedHashMap<>((Map<String, Object>) fields.get("attributes")))
        .authorizationRequestUri((String) fields.get("authorizationRequestUri"))
        .build();
  }

  // ---- sealing ---------------------------------------------------------------------------

  private String seal(Map<String, Object> fields) {
    try {
      byte[] iv = new byte[IV_LENGTH];
      random.nextBytes(iv);
      Cipher cipher = Cipher.getInstance(CIPHER);
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
      cipher.updateAAD(ASSOCIATED_DATA);
      byte[] sealed = cipher.doFinal(JSON.writeValueAsBytes(fields));
      byte[] out = new byte[IV_LENGTH + sealed.length];
      System.arraycopy(iv, 0, out, 0, IV_LENGTH);
      System.arraycopy(sealed, 0, out, IV_LENGTH, sealed.length);
      return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("Cannot seal the OAuth2 authorization request", e);
    }
  }

  /** The cookie's fields, or {@code null} for anything that is not a value this server sealed. */
  private Map<String, Object> open(String value) {
    try {
      byte[] in = Base64.getUrlDecoder().decode(value);
      if (in.length <= IV_LENGTH) {
        return null;
      }
      Cipher cipher = Cipher.getInstance(CIPHER);
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_LENGTH));
      cipher.updateAAD(ASSOCIATED_DATA);
      byte[] plain = cipher.doFinal(in, IV_LENGTH, in.length - IV_LENGTH);
      return JSON.readValue(plain, MAP);
    } catch (GeneralSecurityException | RuntimeException e) {
      // Tampered, truncated, foreign (another deployment's key) or garbage: no stored request.
      log.debug(
          "Ignoring an OAuth2 authorization-request cookie that does not open: {}",
          e.getClass().getSimpleName());
      return null;
    }
  }
}
