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

import io.qnop.security.QnopProperties;
import io.qnop.web.ApiErrorWriter;
import io.qnop.web.security.ratelimit.ChangePasswordRateLimitFilter;
import io.qnop.web.security.ratelimit.ForgotPasswordRateLimitFilter;
import io.qnop.web.security.ratelimit.LoginRateLimitFilter;
import io.qnop.web.security.ratelimit.RefreshRateLimitFilter;
import io.qnop.web.security.ratelimit.RegisterRateLimitFilter;
import io.qnop.web.security.ratelimit.ResetPasswordRateLimitFilter;
import io.qnop.web.security.ratelimit.TrackingRateLimitFilter;
import io.qnop.web.security.ratelimit.VerifyEmailRateLimitFilter;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * The servlet security filter chain for the Community server (issue #10, ADR-0022).
 *
 * <p>The API is stateless: bearer access tokens are validated by the resource-server filter using
 * {@link DelegatingJwtDecoder} (local HMAC + revocation, issue #17), and unauthenticated requests
 * receive a JSON {@code 401} rather than a login redirect. The login endpoint and actuator health
 * are public; refresh/logout are public but ride on the HttpOnly refresh cookie, so they are
 * CSRF-protected via a double-submit cookie token (the rest of the API is token-based and exempt).
 * Everything else requires authentication. Security headers (a strict CSP for a JSON API,
 * frame-deny, referrer policy, HSTS) are applied to every response of this chain; the scrape chain
 * ({@link #metricsScrapeSecurityChain}) serves plain-text metrics to a machine and keeps Spring
 * Security's default headers. CORS is driven by {@link QnopProperties} so the SPA origin is
 * configurable per environment.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfiguration {

  private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L; // one year

  /** Cookie-bearing, state-changing auth endpoints that require a double-submit CSRF token. */
  private static final RequestMatcher AUTH_CSRF_MATCHER =
      request ->
          "POST".equalsIgnoreCase(request.getMethod())
              && ("/api/v1/auth/refresh".equals(request.getRequestURI())
                  || "/api/v1/auth/logout".equals(request.getRequestURI()));

  /**
   * Lets an unattended Prometheus read the scrape (issue #962, ADR-0065). The chain claims only
   * what {@link MetricsScrapeAccess} matches — {@code GET /actuator/prometheus} arriving on the
   * management port or carrying the scrape token — and grants no authentication, so nothing that
   * depends on a role opens with it. Every other request, including a scrape without either, is
   * left to the chains below and their {@code ROLE_ADMIN} rule.
   */
  @Bean
  @Order(0)
  SecurityFilterChain metricsScrapeSecurityChain(HttpSecurity http, MetricsScrapeAccess access)
      throws Exception {
    http.securityMatcher(access)
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
        .csrf(csrf -> csrf.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .httpBasic(httpBasic -> httpBasic.disable())
        .formLogin(formLogin -> formLogin.disable());
    return http.build();
  }

  @Bean
  @Order(2)
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      AuthenticationEntryPoint authenticationEntryPoint,
      AccessDeniedHandler accessDeniedHandler,
      CorsConfigurationSource corsConfigurationSource,
      DelegatingJwtDecoder jwtDecoder,
      LoginRateLimitFilter loginRateLimitFilter,
      RefreshRateLimitFilter refreshRateLimitFilter,
      ChangePasswordRateLimitFilter changePasswordRateLimitFilter,
      RegisterRateLimitFilter registerRateLimitFilter,
      ForgotPasswordRateLimitFilter forgotPasswordRateLimitFilter,
      ResetPasswordRateLimitFilter resetPasswordRateLimitFilter,
      VerifyEmailRateLimitFilter verifyEmailRateLimitFilter,
      TrackingRateLimitFilter trackingRateLimitFilter,
      PasswordChangeRequiredFilter passwordChangeRequiredFilter)
      throws Exception {
    http.csrf(
            csrf ->
                csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                    .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                    .requireCsrfProtectionMatcher(AUTH_CSRF_MATCHER))
        .addFilterAfter(new CsrfCookieFilter(), CsrfFilter.class)
        // Rate-limit auth endpoints (issue #18, ADR-0027). The IP-keyed login/refresh limiters run
        // before CSRF/auth processing so abuse is dropped as cheaply as possible; the
        // change-password
        // limiter runs after bearer authentication (before AuthorizationFilter) so it can key on
        // the
        // authenticated subject.
        .addFilterBefore(loginRateLimitFilter, CsrfFilter.class)
        .addFilterBefore(refreshRateLimitFilter, CsrfFilter.class)
        .addFilterBefore(changePasswordRateLimitFilter, AuthorizationFilter.class)
        // IP-keyed limiters for the public self-service endpoints (issue #20).
        .addFilterBefore(registerRateLimitFilter, CsrfFilter.class)
        .addFilterBefore(forgotPasswordRateLimitFilter, CsrfFilter.class)
        .addFilterBefore(resetPasswordRateLimitFilter, CsrfFilter.class)
        .addFilterBefore(verifyEmailRateLimitFilter, CsrfFilter.class)
        // The measurement endpoint is unauthenticated by necessity (the sign-in
        // screen is measured too), so its ceiling is enforced before anything else
        // touches the request (issue #666).
        .addFilterBefore(trackingRateLimitFilter, CsrfFilter.class)
        // Force a password change before any non-auth resource (issue #20); needs the
        // authenticated subject, so it runs after the authorization filter.
        .addFilterAfter(passwordChangeRequiredFilter, AuthorizationFilter.class)
        .cors(cors -> cors.configurationSource(corsConfigurationSource))
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/actuator/health", "/actuator/health/**")
                    .permitAll()
                    // Health stays reachable for probes; its details are shown to ADMIN only
                    // (management.endpoint.health.roles, issue #923).
                    // Every other management endpoint (prometheus scrape) is
                    // ops-only — an admin bearer token, never anonymous (issue #348). A scrape
                    // from the management port or with the scrape token never gets here: the
                    // metricsScrapeSecurityChain above claims it (issue #962).
                    .requestMatchers("/actuator/**")
                    .hasRole("ADMIN")
                    .requestMatchers(
                        "/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/logout")
                    .permitAll()
                    .requestMatchers(
                        "/api/v1/auth/register",
                        "/api/v1/auth/verify-email",
                        "/api/v1/auth/forgot-password",
                        "/api/v1/auth/reset-password")
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/branding/**")
                    .permitAll()
                    // Avatars are served to <img> elements, which cannot carry a bearer token;
                    // the read path is public (low-sensitivity display pictures, ADR-0031). Upload
                    // and delete stay authenticated/admin via the matchers below.
                    .requestMatchers(HttpMethod.GET, "/api/v1/users/*/avatar")
                    .permitAll()
                    // Team avatars are public for display too (issue #509); writes stay
                    // admin (/admin/teams/**) or authenticated+lead-gated (/teams/*/avatar).
                    .requestMatchers(HttpMethod.GET, "/api/v1/teams/*/avatar")
                    .permitAll()
                    // The SPA needs the public server config before authentication
                    // (enabled OIDC providers, self-registration, edition). OpenAPI
                    // declares GET /config as security: [] — honour that here.
                    .requestMatchers(HttpMethod.GET, "/api/v1/config")
                    .permitAll()
                    // Usage tracking (issue #666) is measured on the sign-in screen
                    // too, so its proxy cannot require a token. It reaches exactly
                    // one configured backend on exactly the paths that backend
                    // declares, and it is rate-limited per IP.
                    .requestMatchers("/t/c/**")
                    .permitAll()
                    .requestMatchers("/api/v1/admin/**")
                    .hasRole("ADMIN")
                    // The organisation-wide audit trail is the first — and for now only —
                    // surface the AUDITOR role unlocks (issue #466, ADR-0042). ADMIN is named
                    // explicitly: there is no RoleHierarchy, so one authority never implies
                    // another.
                    .requestMatchers("/api/v1/audit/**")
                    .hasAnyRole("AUDITOR", "ADMIN")
                    .requestMatchers("/api/**", "/actuator/**")
                    .authenticated()
                    // Everything else is the embedded SPA (ADR-0040): index.html,
                    // hashed assets, and client-side routes that forward to
                    // index.html. Static files carry no secrets — the app's
                    // security lives entirely in the API rules above.
                    .requestMatchers(HttpMethod.GET, "/**")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(
            oauth2 ->
                oauth2.jwt(
                    jwt ->
                        jwt.decoder(jwtDecoder)
                            .jwtAuthenticationConverter(new RoleJwtAuthenticationConverter())))
        .httpBasic(httpBasic -> httpBasic.disable())
        .formLogin(formLogin -> formLogin.disable())
        .exceptionHandling(
            ex ->
                ex.authenticationEntryPoint(authenticationEntryPoint)
                    .accessDeniedHandler(accessDeniedHandler))
        .headers(
            headers ->
                headers
                    // API and actuator responses keep the deny-all CSP; SPA
                    // responses (ADR-0040) need a browser-app policy — see
                    // PathAwareCspHeaderWriter.
                    .addHeaderWriter(new PathAwareCspHeaderWriter())
                    .frameOptions(frame -> frame.deny())
                    .referrerPolicy(
                        referrer ->
                            referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy
                                    .STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                    .httpStrictTransportSecurity(
                        hsts ->
                            hsts.includeSubDomains(true).maxAgeInSeconds(HSTS_MAX_AGE_SECONDS)));
    return http.build();
  }

  /**
   * Dedicated chain for the OIDC/OAuth2 browser login handshake (issue #21). It is scoped to the
   * authorization-start and callback URLs only and, like the API chain, STATELESS (issue #1028,
   * ADR-0067): the in-flight authorization request travels in an encrypted cookie ({@link
   * CookieOAuth2AuthorizationRequestRepository}) and the provider's token lives for the callback
   * request only ({@link RequestScopedOAuth2AuthorizedClientRepository}), so the callback may land
   * on any instance. On success, {@link OidcLoginSuccessHandler} sets the qnop refresh cookie and
   * redirects to the SPA.
   */
  @Bean
  @Order(1)
  // Not registered at all when single sign-on is switched off (issue #674).
  // Hiding the login buttons would leave /oauth2/authorization/{id} answering to
  // anyone who types it; without this chain those paths fall through to the API
  // rules, which do not permit them.
  @ConditionalOnProperty(name = "qnop.features.oidc", havingValue = "true", matchIfMissing = true)
  SecurityFilterChain oidcLoginSecurityChain(
      HttpSecurity http,
      ClientRegistrationRepository clientRegistrationRepository,
      OidcLoginSuccessHandler oidcLoginSuccessHandler,
      PromptAwareOAuth2AuthorizationRequestResolver promptAwareResolver,
      CookieOAuth2AuthorizationRequestRepository authorizationRequestRepository,
      RequestScopedOAuth2AuthorizedClientRepository authorizedClientRepository,
      CorsConfigurationSource corsConfigurationSource)
      throws Exception {
    http.securityMatcher("/oauth2/authorization/**", "/login/oauth2/code/**")
        .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
        .oauth2Login(
            oauth2 ->
                oauth2
                    .clientRegistrationRepository(clientRegistrationRepository)
                    .authorizationEndpoint(
                        endpoint ->
                            endpoint
                                .authorizationRequestResolver(promptAwareResolver)
                                .authorizationRequestRepository(authorizationRequestRepository))
                    .authorizedClientRepository(authorizedClientRepository)
                    .successHandler(oidcLoginSuccessHandler)
                    .failureHandler(oidcLoginFailureHandler()))
        .cors(cors -> cors.configurationSource(corsConfigurationSource))
        .csrf(csrf -> csrf.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
    return http.build();
  }

  /**
   * The default OAuth2 login failure redirect ({@code /login?error}), without the session Spring's
   * handler would otherwise create to remember the exception (issue #1028): a failed callback must
   * leave no state behind either. The SPA reads the error from the URL, not from a session.
   */
  private static SimpleUrlAuthenticationFailureHandler oidcLoginFailureHandler() {
    SimpleUrlAuthenticationFailureHandler handler =
        new SimpleUrlAuthenticationFailureHandler("/login?error");
    handler.setAllowSessionCreation(false);
    return handler;
  }

  /** Writes the uniform {@code ErrorResponse} 401 instead of a login redirect (issue #45). */
  @Bean
  AuthenticationEntryPoint authenticationEntryPoint() {
    return (request, response, authException) ->
        ApiErrorWriter.write(
            response,
            HttpStatus.UNAUTHORIZED,
            "UNAUTHENTICATED",
            "Authentication is required to access this resource.");
  }

  /** Writes the uniform {@code ErrorResponse} 403 for authorization failures (issue #45). */
  @Bean
  AccessDeniedHandler accessDeniedHandler() {
    return (request, response, accessDeniedException) ->
        ApiErrorWriter.write(
            response,
            HttpStatus.FORBIDDEN,
            "FORBIDDEN",
            "You do not have permission to access this resource.");
  }

  @Bean
  CorsConfigurationSource corsConfigurationSource(QnopProperties properties) {
    CorsConfiguration config = new CorsConfiguration();
    config.setAllowedOrigins(properties.cors().allowedOrigins());
    config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
    // Explicit headers, not "*": the CORS spec forbids the wildcard together with
    // allowCredentials=true, so browsers reject "*" for credentialed requests (issue #336).
    // These cover the SPA's calls: JSON bodies, the Bearer token, and the CSRF header.
    config.setAllowedHeaders(List.of("Content-Type", "Authorization", "X-XSRF-TOKEN"));
    config.setAllowCredentials(true);
    config.setMaxAge(3_600L);
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
    source.registerCorsConfiguration("/**", config);
    return source;
  }
}
