package com.oneul.shareroom.auth;

import com.oneul.shareroom.account.AccountService;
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
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http, ApiSecurityErrors errors,
            ObjectProvider<ClientRegistrationRepository> registrations, AccountService accounts,
            ObjectProvider<PilotAccounts> pilotAccounts) {
        var trustResolver = new AuthenticationTrustResolverImpl();
        var pilot = pilotAccounts.getIfAvailable();
        var registration = registrations.getIfAvailable();
        Assert.state(pilot == null || registration != null, "Google OAuth must be configured for the pilot");
        http.authorizeHttpRequests(auth -> {
                    if (pilot == null) {
                        auth.requestMatchers("/api/**").authenticated();
                    } else {
                        auth.requestMatchers("/actuator/health").permitAll()
                                .requestMatchers("/actuator/**", "/api/operator/**").denyAll()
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
                                errors.invalidCsrf(response);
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
                        var accountId = accounts.linkOidcAccount(idToken.getIssuer().toExternalForm(),
                                idToken.getSubject(), verifiedUser.getFullName());
                        return new AccountOidcUser(accountId, verifiedUser);
                    }))
                    .defaultSuccessUrl("/", true)
                    .failureUrl("/?login=failed"));
        }

        return http.build();
    }
}
