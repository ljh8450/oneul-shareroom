package com.oneul.shareroom.auth.infrastructure;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import com.oneul.shareroom.account.application.AccountService;
import com.oneul.shareroom.support.ServicePerformance;
import com.oneul.shareroom.today.application.TodayService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.util.Assert;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http, ApiSecurityErrors errors,
            ObjectProvider<ClientRegistrationRepository> registrations, AccountService accounts, TodayService today,
            ObjectProvider<PilotAccounts> pilotAccounts, ServicePerformance performance) {
        var trustResolver = new AuthenticationTrustResolverImpl();
        var pilot = pilotAccounts.getIfAvailable();
        var registration = registrations.getIfAvailable();
        Assert.state(pilot == null || registration != null, "Google OAuth must be configured for the pilot");
        var billingWebhook = org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
                .withDefaults().matcher(org.springframework.http.HttpMethod.POST, "/api/billing/events");
        var nativeScreen = org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
                .withDefaults().matcher(org.springframework.http.HttpMethod.POST, "/api/native-screen/lease");
        http.csrf(csrf -> csrf.ignoringRequestMatchers(billingWebhook, nativeScreen))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(billingWebhook, nativeScreen).permitAll();
                    if (pilot == null) {
                        auth.requestMatchers("/api/**").authenticated();
                    } else {
                        auth.requestMatchers("/actuator/health").permitAll()
                                .requestMatchers("/actuator/**").denyAll()
                                .requestMatchers("/api/**").access((authentication, context) -> {
                                    var current = authentication.get();
                                    return new AuthorizationDecision(trustResolver.isAuthenticated(current)
                                            && pilot.allows(current.getPrincipal()));
                                });
                    }
                    auth.anyRequest().permitAll();
                })
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                // Authenticate and enforce the pilot allowlist before loading any private friend data.
                .addFilterAfter(new OncePerRequestFilter() {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                            FilterChain chain) throws ServletException, IOException {
                        var authentication = SecurityContextHolder.getContext().getAuthentication();
                        String api = request.getContextPath() + "/api/";
                        if (request.getRequestURI().startsWith(api) && authentication != null
                                && authentication.getPrincipal() instanceof AccountOidcUser user) {
                            var actor = user.getAccountId();
                            // A tab can outlive the cookie it started with. This assertion can only deny access.
                            String expected = request.getHeader("X-Expected-Account");
                            if (expected != null && !actor.toString().equals(expected)) {
                                errors.loginRequired(response);
                                return;
                            }
                            boolean me = "GET".equals(request.getMethod()) && request.getRequestURI().equals(api + "me");
                            if (me && "1".equals(request.getHeader(AccountService.VerifiedToday.HEADER))) {
                                var entry = today.entry(actor);
                                if (entry.isEmpty()) {
                                    errors.loginRequired(response);
                                    return;
                                }
                                request.setAttribute(AccountService.VerifiedToday.class.getName(), entry.get());
                            } else if (me) {
                                // The same active and deletion-ledger checks are part of this one profile read.
                                var profile = accounts.profile(actor);
                                if (profile.isEmpty()) {
                                    errors.loginRequired(response);
                                    return;
                                }
                                request.setAttribute(AccountService.VerifiedProfile.class.getName(),
                                        new AccountService.VerifiedProfile(actor, profile.get()));
                            } else if ("GET".equals(request.getMethod()) && request.getRequestURI().equals(api + "friends/entry")) {
                                // The profile query checks both deletion markers in the same snapshot as the list.
                                var entry = accounts.friendEntry(actor);
                                if (entry.isEmpty()) {
                                    errors.loginRequired(response);
                                    return;
                                }
                                request.setAttribute(AccountService.FriendEntry.class.getName(), entry.get());
                            } else if (!accounts.isActive(actor)) {
                                errors.loginRequired(response);
                                return;
                            }
                        }
                        chain.doFilter(request, response);
                    }
                }, AuthorizationFilter.class)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, cause) -> errors.loginRequired(response))
                        .accessDeniedHandler((request, response, cause) -> {
                            var authentication = SecurityContextHolder.getContext().getAuthentication();
                            if (!trustResolver.isAuthenticated(authentication)) {
                                errors.loginRequired(response);
                            } else if (pilot != null && !pilot.allows(authentication.getPrincipal())) {
                                var session = request.getSession(false);
                                if (session != null) {
                                    session.invalidate();
                                }
                                errors.loginRequired(response);
                            } else if (cause instanceof CsrfException) {
                                // CsrfFilter precedes the account assertion. A switched cookie must trigger
                                // a session refresh without waiting for another mutation or replaying it.
                                String expected = request.getHeader("X-Expected-Account");
                                if (expected != null && authentication.getPrincipal() instanceof AccountOidcUser user
                                        && !user.getAccountId().toString().equals(expected)) {
                                    errors.loginRequired(response);
                                } else {
                                    errors.invalidCsrf(response);
                                }
                            } else {
                                errors.forbidden(response);
                            }
                        }));

        if (registration != null) {
            var oidcUsers = new OidcUserService();
            var authorizationRequests = new DefaultOAuth2AuthorizationRequestResolver(
                    registration, "/oauth2/authorization");
            authorizationRequests.setAuthorizationRequestCustomizer(request -> request
                    .additionalParameters(parameters -> parameters.put("prompt", "select_account")));
            http.oauth2Login(login -> login.clientRegistrationRepository(registration)
                    .authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(authorizationRequests))
                    .userInfoEndpoint(info -> info.oidcUserService(request -> {
                        var verifiedUser = oidcUsers.loadUser(request);
                        if (pilot != null && !pilot.allows(verifiedUser)) {
                            throw new OAuth2AuthenticationException("pilot_access_denied");
                        }
                        var idToken = verifiedUser.getIdToken();
                        var linked = accounts.linkOidcAccount(idToken.getIssuer().toExternalForm(),
                                idToken.getSubject(), verifiedUser.getFullName());
                        return new AccountOidcUser(linked.id(), verifiedUser, linked.created());
                    }))
                    .successHandler((request, response, authentication) -> {
                        var session = request.getSession();
                        session.setMaxInactiveInterval(GoogleOidcConfiguration.LOGIN_SECONDS);
                        session.setAttribute("skipLoginReturn", Boolean.TRUE);
                        if (authentication.getPrincipal() instanceof AccountOidcUser user) {
                            performance.finishVisit(session, user.getAccountId(), user.newRegistration()
                                    && ServicePerformance.consented(request));
                        }
                        request.setAttribute(GoogleOidcConfiguration.LOGIN_SUCCESS, true);
                        session.removeAttribute(org.springframework.security.web.WebAttributes.AUTHENTICATION_EXCEPTION);
                        response.sendRedirect(request.getContextPath() + "/");
                    })
                    .failureUrl("/?login=failed"));
        }

        return http.build();
    }
}
