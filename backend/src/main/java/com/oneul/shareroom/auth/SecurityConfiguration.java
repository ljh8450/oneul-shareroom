package com.oneul.shareroom.auth;

import com.oneul.shareroom.account.AccountService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    @Bean
    SecurityFilterChain applicationSecurity(HttpSecurity http, ApiSecurityErrors errors,
            ObjectProvider<ClientRegistrationRepository> registrations, AccountService accounts) {
        var trustResolver = new AuthenticationTrustResolverImpl();
        http.authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .requestCache(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, cause) -> errors.loginRequired(response))
                        .accessDeniedHandler((request, response, cause) -> {
                            var authentication = SecurityContextHolder.getContext().getAuthentication();
                            if (!trustResolver.isAuthenticated(authentication)) {
                                errors.loginRequired(response);
                            } else if (cause instanceof CsrfException) {
                                errors.invalidCsrf(response);
                            } else {
                                errors.forbidden(response);
                            }
                        }));

        var registration = registrations.getIfAvailable();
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
