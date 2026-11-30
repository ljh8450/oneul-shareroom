package com.oneul.shareroom;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ShareroomApplicationTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SessionRepository<?> sessions;

    @Test
    void reportsUpOverHttpWhenTheApplicationStarts() {
        var response = RestClient.create("http://127.0.0.1:" + port)
                .get()
                .uri("/actuator/health")
                .retrieve()
                .toEntity(new ParameterizedTypeReference<Map<String, Object>>() {});

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("status", "UP");
    }

    @Test
    void appliesBothFlywayMigrationsToAnEmptyDatabase() {
        var versions = jdbc.queryForList("""
                SELECT version
                FROM flyway_schema_history
                WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class);

        assertThat(versions).containsSubsequence("1", "2");
    }

    @Test
    void acceptsEachIssuerAndSubjectPairOnlyOnce() {
        insertAccount("https://issuer.example", "first");

        assertThatThrownBy(() -> insertAccount("https://issuer.example", "first"))
                .isInstanceOf(DuplicateKeyException.class);

        insertAccount("https://issuer.example", "second");
        insertAccount("https://another-issuer.example", "first");
    }

    @Test
    void storesAndDeletesSessionsAndAttributesInPostgres() {
        String sessionId = saveSampleSession(sessions);

        Session restored = sessions.findById(sessionId);
        assertThat(restored).isNotNull();
        assertThat(restored.<String>getAttribute("sample")).isEqualTo("saved");

        sessions.deleteById(sessionId);

        assertThat(sessions.findById(sessionId)).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM spring_session_attributes WHERE attribute_name = ?",
                Long.class, "sample")).isZero();
    }

    private <S extends Session> String saveSampleSession(SessionRepository<S> repository) {
        S session = repository.createSession();
        session.setAttribute("sample", "saved");
        repository.save(session);
        return session.getId();
    }

    private void insertAccount(String issuer, String subject) {
        jdbc.update("""
                INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, ?, ?, ?)
                """, UUID.randomUUID(), issuer, subject, "테스트 계정");
    }
}
