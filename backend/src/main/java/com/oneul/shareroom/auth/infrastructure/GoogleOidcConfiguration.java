package com.oneul.shareroom.auth.infrastructure;

import java.net.URI;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.jdbc.PostgreSqlJdbcIndexedSessionRepositoryCustomizer;
import org.springframework.session.web.http.DefaultCookieSerializer;
import org.springframework.util.Assert;

@Configuration(proxyBeanMethods = false)
class GoogleOidcConfiguration {
    static final int LOGIN_SECONDS = Math.toIntExact(java.time.Duration.ofDays(30).toSeconds());
    static final String LOGIN_SUCCESS = GoogleOidcConfiguration.class.getName() + ".login";
    static final String PUBLIC_ORIGIN = "${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}";

    @Bean
    PostgreSqlJdbcIndexedSessionRepositoryCustomizer postgresSessionAttributes() {
        return new PostgreSqlJdbcIndexedSessionRepositoryCustomizer();
    }

    @Bean
    @ConditionalOnProperty(name = "google.client.id")
    ClientRegistrationRepository googleClientRegistration(
            @Value("${google.client.id}") String clientId,
            @Value("${google.client.secret}") String clientSecret,
            @Value(PUBLIC_ORIGIN) URI origin, ObjectProvider<PilotAccounts> pilotAccounts) {
        Assert.hasText(clientId, "GOOGLE_CLIENT_ID must be set");
        Assert.hasText(clientSecret, "GOOGLE_CLIENT_SECRET must be set");
        Assert.isTrue(origin.getHost() != null && origin.getUserInfo() == null
                        && origin.getQuery() == null && origin.getFragment() == null
                        && (origin.getPath().isEmpty() || origin.getPath().equals("/"))
                        && ("https".equalsIgnoreCase(origin.getScheme())
                            || ("http".equalsIgnoreCase(origin.getScheme()) && "localhost".equals(origin.getHost()))),
                "SHAREROOM_PUBLIC_ORIGIN must be an HTTPS origin or http://localhost for development");
        var pilot = pilotAccounts.getIfAvailable();
        Assert.isTrue(pilot == null || "https".equalsIgnoreCase(origin.getScheme()),
                "The pilot requires an HTTPS SHAREROOM_PUBLIC_ORIGIN");
        var registration = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId(clientId)
                .clientSecret(clientSecret)
                .scope(pilot == null ? new String[] {"openid", "profile"} : new String[] {"openid", "profile", "email"})
                .redirectUri(origin.resolve("/login/oauth2/code/google").toString())
                .build();
        return new InMemoryClientRegistrationRepository(registration);
    }

    @Bean
    CookieSerializer sessionCookie(@Value(PUBLIC_ORIGIN) URI origin) {
        var serializer = new DefaultCookieSerializer() {
            @Override
            public void writeCookieValue(CookieSerializer.CookieValue value) {
                // Keep anonymous OAuth state transient and never extend a deletion cookie.
                if (Boolean.TRUE.equals(value.getRequest().getAttribute(LOGIN_SUCCESS))
                        && value.getCookieMaxAge() != 0 && !value.getCookieValue().isEmpty()) {
                    value.setCookieMaxAge(LOGIN_SECONDS);
                }
                super.writeCookieValue(value);
            }
        };
        serializer.setCookieName("SESSION");
        serializer.setUseHttpOnlyCookie(true);
        serializer.setSameSite("Lax");
        if ("https".equalsIgnoreCase(origin.getScheme())) {
            serializer.setUseSecureCookie(true);
        }
        return serializer;
    }
}
