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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.stereotype.Component;

/**
 * Holds the provider's authorized client (its access token) for the duration of the callback
 * request only (issue #1028). qnop needs that token once, inside {@link OidcLoginSuccessHandler}
 * (the GitHub e-mail fallback), and keeps its own session afterwards; an application-wide in-memory
 * store would grow with every login and exist on one instance only.
 */
@Component
public class RequestScopedOAuth2AuthorizedClientRepository
    implements OAuth2AuthorizedClientRepository {

  private static final String ATTRIBUTE_PREFIX =
      RequestScopedOAuth2AuthorizedClientRepository.class.getName() + ".";

  @Override
  @SuppressWarnings("unchecked")
  public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
      String clientRegistrationId, Authentication principal, HttpServletRequest request) {
    return (T) request.getAttribute(ATTRIBUTE_PREFIX + clientRegistrationId);
  }

  @Override
  public void saveAuthorizedClient(
      OAuth2AuthorizedClient authorizedClient,
      Authentication principal,
      HttpServletRequest request,
      HttpServletResponse response) {
    request.setAttribute(
        ATTRIBUTE_PREFIX + authorizedClient.getClientRegistration().getRegistrationId(),
        authorizedClient);
  }

  @Override
  public void removeAuthorizedClient(
      String clientRegistrationId,
      Authentication principal,
      HttpServletRequest request,
      HttpServletResponse response) {
    request.removeAttribute(ATTRIBUTE_PREFIX + clientRegistrationId);
  }
}
