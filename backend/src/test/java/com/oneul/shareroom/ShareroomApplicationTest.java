package com.oneul.shareroom;

import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.session.jdbc.cleanup-cron=-")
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

    @Autowired
    private DataSource dataSource;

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
    void appliesFlywayV1ThroughV3ToAnEmptyDatabase() {
        var versions = jdbc.queryForList("""
                SELECT version
                FROM flyway_schema_history
                WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class);

        assertThat(versions).containsSubsequence("1", "2", "3");
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema()
                """, String.class)).contains("accounts", "spring_session", "spring_session_attributes",
                "teams", "memberships", "invitations", "write_requests");
    }

    @Test
    void upgradesFromV2WithoutChangingExistingAccountOrSessionData() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v2").target("2").load().migrate();
        UUID account = UUID.randomUUID();
        String session = UUID.randomUUID().toString();
        byte[] attribute = {1, 2, 3};
        jdbc.update("""
                INSERT INTO upgrade_v2.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'existing', '기존 계정')
                """, account);
        jdbc.update("""
                INSERT INTO upgrade_v2.spring_session (primary_id, session_id, creation_time, last_access_time,
                        max_inactive_interval, expiry_time, principal_name)
                VALUES (?, ?, 1000, 2000, 1800, 1802000, ?)
                """, session, session, account.toString());
        jdbc.update("""
                INSERT INTO upgrade_v2.spring_session_attributes (session_primary_id, attribute_name, attribute_bytes)
                VALUES (?, 'existing', ?)
                """, session, attribute);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v2").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("3");
        assertThat(jdbc.queryForObject("SELECT display_name FROM upgrade_v2.accounts WHERE id = ?",
                String.class, account)).isEqualTo("기존 계정");
        assertThat(jdbc.queryForObject("""
                SELECT a.attribute_bytes FROM upgrade_v2.spring_session_attributes a
                JOIN upgrade_v2.spring_session s ON s.primary_id = a.session_primary_id
                WHERE s.session_id = ? AND s.principal_name = ? AND a.attribute_name = 'existing'
                """, byte[].class, session, account.toString())).isEqualTo(attribute);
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
