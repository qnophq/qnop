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

import io.qnop.observability.metrics.AuthMeters;
import io.qnop.observability.metrics.AuthMeters.LoginOutcome;
import io.qnop.observability.metrics.AuthMeters.Method;
import io.qnop.security.QnopProperties;
import io.qnop.service.RefreshTokenService;
import io.qnop.service.RefreshTokenService.IssuedRefreshToken;
import io.qnop.service.oidc.OidcAccountDisabledException;
import io.qnop.service.oidc.OidcEmailMissingException;
import io.qnop.service.oidc.OidcLoginService;
import io.qnop.service.oidc.OidcLoginService.LoginResult;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

/**
 * Completes an OIDC/OAuth2 browser login (issue #21): provisions/links the local user, mints a qnop
 * refresh session (reusing the issue-#17 refresh-token + cookie machinery), and redirects to the
 * SPA. The access token is delivered by the SPA's subsequent {@code /api/v1/auth/refresh} call, so
 * it never travels in a URL. The provider's access token (used only for the GitHub email fallback)
 * is read from the callback request's {@link OAuth2AuthorizedClientRepository} (issue #1028).
 *
 * <p>This handler runs <em>only after</em> Spring Security's {@code
 * OAuth2LoginAuthenticationFilter} has already authenticated the callback — which includes
 * validating the {@code state} parameter against the authorization request stored at initiation. A
 * forged or absent {@code state} fails in that filter and never reaches here, so this handler mints
 * a session only for a state-validated response (issue #321). The chain does not override that
 * default validation.
 */
@Component
public class OidcLoginSuccessHandler implements AuthenticationSuccessHandler {

  private static final Logger log = LoggerFactory.getLogger(OidcLoginSuccessHandler.class);

  private final OidcLoginService oidcLoginService;
  private final RefreshTokenService refreshTokenService;
  private final RefreshTokenCookieFactory cookieFactory;
  private final OAuth2AuthorizedClientRepository authorizedClients;
  private final QnopProperties properties;
  private final AuthMeters meters;

  public OidcLoginSuccessHandler(
      OidcLoginService oidcLoginService,
      RefreshTokenService refreshTokenService,
      RefreshTokenCookieFactory cookieFactory,
      OAuth2AuthorizedClientRepository authorizedClients,
      QnopProperties properties,
      AuthMeters meters) {
    this.oidcLoginService = oidcLoginService;
    this.refreshTokenService = refreshTokenService;
    this.cookieFactory = cookieFactory;
    this.authorizedClients = authorizedClients;
    this.properties = properties;
    this.meters = meters;
  }

  @Override
  public void onAuthenticationSuccess(
      HttpServletRequest request, HttpServletResponse response, Authentication authentication)
      throws IOException {
    OAuth2AuthenticationToken token = (OAuth2AuthenticationToken) authentication;
    String target;
    try {
      LoginResult result =
          oidcLoginService.completeLogin(token, providerAccessToken(token, request));
      IssuedRefreshToken refresh = refreshTokenService.issue(result.userId());
      response.addHeader(
          HttpHeaders.SET_COOKIE,
          cookieFactory.build(refresh.plaintext(), refresh.maxAge()).toString());
      target = frontendBase() + "/";
      // Counted once nothing in here can still fail, so one attempt is one outcome.
      meters.login(Method.OIDC, LoginOutcome.SUCCESS);
    } catch (RuntimeException e) {
      meters.login(Method.OIDC, outcomeOf(e));
      log.warn("OIDC login could not be completed: {}", e.getMessage());
      target = frontendBase() + "/login?error=" + errorCode(e);
    }
    response.sendRedirect(target);
  }

  /** A disabled account or a missing address is the account's doing; anything else is ours. */
  private static LoginOutcome outcomeOf(RuntimeException e) {
    return e instanceof OidcAccountDisabledException || e instanceof OidcEmailMissingException
        ? LoginOutcome.REJECTED
        : LoginOutcome.ERROR;
  }

  /**
   * Maps a login failure to a stable, non-sensitive code the SPA turns into a localized message.
   * Only the category crosses the redirect URL — never the raw exception text.
   */
  private static String errorCode(RuntimeException e) {
    if (e instanceof OidcAccountDisabledException) {
      return "account_disabled";
    }
    if (e instanceof OidcEmailMissingException) {
      return "email_missing";
    }
    return "oidc";
  }

  private String providerAccessToken(OAuth2AuthenticationToken token, HttpServletRequest request) {
    OAuth2AuthorizedClient client =
        authorizedClients.loadAuthorizedClient(
            token.getAuthorizedClientRegistrationId(), token, request);
    return client == null || client.getAccessToken() == null
        ? null
        : client.getAccessToken().getTokenValue();
  }

  /**
   * The post-OIDC-login redirect base (issue #178): a dedicated, CORS-independent setting. Blank
   * means same-origin relative redirects (SPA served from the API origin); a configured value is an
   * absolute, trailing-slash-trimmed {@code https://…} base for a separately-hosted SPA.
   */
  private String frontendBase() {
    return properties.auth().oidc().frontendBaseUrl();
  }
}
