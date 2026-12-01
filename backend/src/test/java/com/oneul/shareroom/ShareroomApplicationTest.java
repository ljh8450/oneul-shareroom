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
import org.springframework.dao.DataIntegrityViolationException;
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
    void appliesFlywayV1ThroughV4ToAnEmptyDatabase() {
        var versions = jdbc.queryForList("""
                SELECT version
                FROM flyway_schema_history
                WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class);

        assertThat(versions).containsSubsequence("1", "2", "3", "4");
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema()
                """, String.class)).contains("accounts", "spring_session", "spring_session_attributes",
                "teams", "memberships", "invitations", "write_requests", "meetings", "preparations");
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

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v2").target("3").load().migrate();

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
    void upgradesFromV3AndPreservesExistingAccountsTeamsAndSessions() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v3").target("3").load().migrate();
        UUID account = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        String session = UUID.randomUUID().toString();
        byte[] attribute = {4, 5, 6};
        jdbc.update("""
                INSERT INTO upgrade_v3.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'v3-existing', '기존 팀장')
                """, account);
        jdbc.update("INSERT INTO upgrade_v3.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v3.memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, membership, team, account);
        jdbc.update("""
                INSERT INTO upgrade_v3.spring_session (primary_id, session_id, creation_time, last_access_time,
                        max_inactive_interval, expiry_time, principal_name)
                VALUES (?, ?, 1000, 2000, 1800, 1802000, ?)
                """, session, session, account.toString());
        jdbc.update("""
                INSERT INTO upgrade_v3.spring_session_attributes (session_primary_id, attribute_name, attribute_bytes)
                VALUES (?, 'existing', ?)
                """, session, attribute);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v3").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("4");
        assertThat(jdbc.queryForMap("""
                SELECT a.display_name, t.name, m.role
                FROM upgrade_v3.memberships m
                JOIN upgrade_v3.teams t ON t.id = m.team_id
                JOIN upgrade_v3.accounts a ON a.id = m.account_id
                WHERE m.id = ? AND t.id = ? AND a.id = ?
                """, membership, team, account)).containsEntry("display_name", "기존 팀장")
                .containsEntry("name", "기존 팀").containsEntry("role", "LEADER");
        assertThat(jdbc.queryForObject("""
                SELECT a.attribute_bytes FROM upgrade_v3.spring_session_attributes a
                JOIN upgrade_v3.spring_session s ON s.primary_id = a.session_primary_id
                WHERE s.session_id = ? AND s.principal_name = ? AND a.attribute_name = 'existing'
                """, byte[].class, session, account.toString())).isEqualTo(attribute);
        assertThat(jdbc.update("""
                INSERT INTO upgrade_v3.meetings (id, team_id, title, status)
                VALUES (?, ?, '첫 회차', 'UNSCHEDULED')
                """, UUID.randomUUID(), team)).isEqualTo(1);
    }

    @Test
    void enforcesOneOpenMeetingAndSameTeamReferencesInPostgres() {
        UUID team = UUID.randomUUID();
        UUID otherTeam = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID foreignMembership = UUID.randomUUID();
        UUID account = insertAccount("https://issuer.example", "foreign-meeting-member");
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, '첫 팀'), (?, '둘째 팀')", team, otherTeam);
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, foreignMembership, otherTeam, account);
        jdbc.update("INSERT INTO meetings (id, team_id, title, status) VALUES (?, ?, '회차', 'UNSCHEDULED')",
                meeting, team);

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO meetings (id, team_id, title, status, starts_at)
                VALUES (?, ?, '중복 회차', 'SCHEDULED', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), team)).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO meetings (id, team_id, previous_meeting_id, title, status)
                VALUES (?, ?, ?, '다른 팀의 후속 회차', 'UNSCHEDULED')
                """, UUID.randomUUID(), otherTeam, meeting)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '다른 팀의 준비', 'MEETING_START', 0)
                """, UUID.randomUUID(), otherTeam, meeting)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preparations (id, team_id, meeting_id, assignee_membership_id, title, due_kind, position)
                VALUES (?, ?, ?, ?, '다른 팀 담당자', 'MEETING_START', 0)
                """, UUID.randomUUID(), team, meeting, foreignMembership))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '고정 기한 누락', 'FIXED', 0)
                """, UUID.randomUUID(), team, meeting)).isInstanceOf(DataIntegrityViolationException.class);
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

    private UUID insertAccount(String issuer, String subject) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, ?, ?, ?)
                """, id, issuer, subject, "테스트 계정");
        return id;
    }
}
