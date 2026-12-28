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
@org.springframework.test.annotation.DirtiesContext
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
    void leavesPrometheusUnexposedWithoutTheMetricsProfile() {
        var status = RestClient.create("http://127.0.0.1:" + port)
                .get().uri("/actuator/prometheus")
                .exchange((request, response) -> response.getStatusCode());

        assertThat(status).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void appliesFlywayMigrationsToAnEmptyDatabase() {
        var versions = jdbc.queryForList("""
                SELECT version
                FROM flyway_schema_history
                WHERE success AND version IS NOT NULL
                ORDER BY installed_rank
                """, String.class);

        assertThat(versions).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35", "36", "37", "38", "39", "40", "41", "42", "43", "44", "45", "46", "47", "48", "49", "50", "51", "52");
        assertThat(jdbc.queryForList("""
                SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema()
                """, String.class)).contains("accounts", "spring_session", "spring_session_attributes",
                "study_timers", "study_intervals", "study_shares", "study_goals", "team_goals", "cheer_links", "team_cheers", "team_cheer_reactions", "teams", "memberships", "invitations", "write_requests", "meetings", "preparations",
                "materials", "meeting_materials", "personal_tasks", "push_subscriptions", "reminder_preferences",
                "reminder_jobs", "team_audit_events", "personal_events", "routine_templates", "routine_days", "routine_entries",
                "reflections", "reflection_moves", "personal_task_shares", "meeting_availability",
                "meeting_attendance", "meeting_attendance_versions", "meeting_minutes_drafts", "minutes_publications",
                "team_templates", "template_versions", "meeting_template_versions", "file_assets", "meeting_file_versions",
                "meeting_document_drafts", "meeting_document_versions", "meeting_document_sources",
                "presentation_states", "meeting_events", "meeting_feedback", "meeting_chat_messages", "chat_attachments",
                "meeting_notice_message_sources", "meeting_followup_agenda", "feedback_transfers", "feedback_transfer_sources", "incident_delivery_alerts", "ai_call_attempts");
    }

    @Test
    void upgradesFromV50LeavingExistingStudyTimeAndPausesUnassigned() {
        Flyway.configure().dataSource(dataSource).schemas("study_v50").target("50").load().migrate();
        UUID owner = UUID.randomUUID(), peer = UUID.randomUUID(), timer = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO study_v50.accounts(id, oidc_issuer, oidc_subject, display_name)
                VALUES (?,'fixture','one','기존'),(?,'fixture','two','친구')
                """, owner, peer);
        jdbc.update("""
                INSERT INTO study_v50.friendships(id,sender,recipient,created_at,accepted_at)
                VALUES(gen_random_uuid(),?,?,now(),now())
                """, owner,peer);
        jdbc.update("""
                INSERT INTO study_v50.study_shares(friendship_id,account_id,mode,granted_at)
                SELECT id,sender,'TIME',now() FROM study_v50.friendships
                """);
        jdbc.update("INSERT INTO study_v50.study_timers VALUES(?,?,25,900000,NULL)", owner,timer);
        jdbc.update("""
                INSERT INTO study_v50.study_intervals VALUES(gen_random_uuid(),?,?,now()-interval '10 minutes',now())
                """,owner,timer);
        var upgrade = Flyway.configure().dataSource(dataSource).schemas("study_v50").target("51").load();
        assertThat(upgrade.migrate().migrationsExecuted).isOne();
        upgrade.validate();
        assertThat(upgrade.migrate().migrationsExecuted).isZero();
        var sync = Flyway.configure().dataSource(dataSource).schemas("study_v50").target("52").load();
        assertThat(sync.migrate().migrationsExecuted).isOne();
        sync.validate();
        assertThat(sync.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_v50.study_goals", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM study_v50.study_timers t
                JOIN study_v50.study_intervals i ON i.timer_id=t.id AND i.account_id=t.account_id
                JOIN study_v50.study_shares s ON s.account_id=t.account_id
                WHERE t.account_id=? AND t.id=? AND t.task_id IS NULL AND i.task_id IS NULL
                  AND t.remaining_ms=900000 AND t.deadline IS NULL AND s.mode='TIME'
                  AND i.ends_at-i.started_at=interval '10 minutes'
                """,Integer.class,owner,timer)).isOne();
    }

    @Test
    void upgradesFromV16PreservingExistingTeamAccessAndSchedule() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v16").target("16").load().migrate();
        UUID account = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade_v16.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'v16-existing', '기존 계정')
                """, account);
        jdbc.update("INSERT INTO upgrade_v16.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v16.memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), team, account);
        jdbc.update("""
                INSERT INTO upgrade_v16.meetings (id, team_id, title, status, starts_at)
                VALUES (?, ?, '기존 회차', 'SCHEDULED', CURRENT_TIMESTAMP + INTERVAL '1 day')
                """, meeting, team);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v16").target("27").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(10);
        var pilotUpgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v16").target("32").load().migrate();
        assertThat(pilotUpgrade.migrationsExecuted).isEqualTo(5);
        assertThat(jdbc.queryForObject("""
                SELECT checksum FROM upgrade_v16.flyway_schema_history
                WHERE success AND version = '32' AND script = 'V32__sync_pilot_web_incidents.sql'
                """, Integer.class)).isEqualTo(1784552228);
        var production = Flyway.configure().dataSource(dataSource).schemas("upgrade_v16").target("33").load();
        assertThat(production.migrate().migrationsExecuted).isOne();
        var liveUpgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v16").load();
        assertThat(liveUpgrade.migrate().migrationsExecuted).isEqualTo(19);
        assertThat(jdbc.queryForObject("SELECT guide_pending FROM upgrade_v16.accounts WHERE id = ?",
                Boolean.class, account)).isFalse();
        assertThat(liveUpgrade.migrate().migrationsExecuted).isZero();
        liveUpgrade.validate();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM upgrade_v16.ai_call_attempts
                """, Integer.class)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT version FROM upgrade_v16.flyway_schema_history
                WHERE success AND version IS NOT NULL AND installed_rank > (SELECT installed_rank FROM upgrade_v16.flyway_schema_history WHERE version = '16')
                ORDER BY installed_rank
                """, String.class)).containsExactly("17", "18", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35", "36", "37", "38", "39", "40", "41", "42", "43", "44", "45", "46", "47", "48", "49", "50", "51", "52");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.tables WHERE table_schema = 'upgrade_v16'
                  AND table_name = 'native_screen_grants'
                """, Integer.class)).isOne();
        assertThat(jdbc.queryForMap("""
                SELECT a.display_name, a.deleted_at, m.role, e.plan, e.metrics_enabled
                FROM upgrade_v16.accounts a JOIN upgrade_v16.memberships m ON m.account_id = a.id
                JOIN upgrade_v16.effective_team_entitlements e ON e.team_id = m.team_id
                WHERE a.id = ? AND m.team_id = ? AND m.revoked_at IS NULL
                """, account, team)).containsEntry("display_name", "기존 계정").containsEntry("deleted_at", null)
                .containsEntry("role", "LEADER").containsEntry("plan", "PILOT").containsEntry("metrics_enabled", false);
        assertThat(jdbc.queryForObject("""
                SELECT status FROM upgrade_v16.visible_team_meetings WHERE team_id = ? AND id = ?
                """, String.class, team, meeting)).isEqualTo("SCHEDULED");
        assertThat(jdbc.queryForObject("""
                SELECT imported FROM upgrade_v16.meeting_schedule_events WHERE team_id = ? AND meeting_id = ?
                """, Boolean.class, team, meeting)).isTrue();
    }

    @Test
    void upgradesFromV8WithoutRewritingExistingProfilesOrLeaders() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v8").target("8").load().migrate();
        UUID account = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade_v8.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'v8-existing', '기존 팀장')
                """, account);
        jdbc.update("INSERT INTO upgrade_v8.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v8.memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, membership, team, account);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v8").target("9").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT a.oidc_subject, a.display_name, m.role, t.name
                FROM upgrade_v8.memberships m JOIN upgrade_v8.accounts a ON a.id = m.account_id
                JOIN upgrade_v8.teams t ON t.id = m.team_id WHERE m.id = ?
                """, membership)).containsEntry("oidc_subject", "v8-existing").containsEntry("display_name", "기존 팀장")
                .containsEntry("role", "LEADER").containsEntry("name", "기존 팀");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_v8.team_audit_events", Long.class)).isZero();
    }

    @Test
    void upgradesFromV9AndV12WithoutRewritingExistingCapturedPreparation() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v9").target("9").load().migrate();
        UUID owner = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID preparation = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade_v9.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'v9-existing', '기존 멤버')
                """, owner);
        jdbc.update("INSERT INTO upgrade_v9.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("INSERT INTO upgrade_v9.meetings (id, team_id, title, status) VALUES (?, ?, '회차', 'UNSCHEDULED')",
                meeting, team);
        jdbc.update("""
                INSERT INTO upgrade_v9.preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '준비', 'MEETING_START', 0)
                """, preparation, team, meeting);
        jdbc.update("""
                INSERT INTO upgrade_v9.personal_tasks
                    (id, owner_id, preparation_id, title, planned_date, completed_at, memo, version)
                VALUES (?, ?, ?, '준비', '2029-11-25', '2029-11-25T01:23:45Z', '기존 메모', 5)
                """, task, owner, preparation);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v9").target("10").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT preparation_id, version, completed_at IS NOT NULL AS completed, memo, planned_date::text AS date
                FROM upgrade_v9.personal_tasks WHERE id = ?
                """, task)).containsEntry("preparation_id", preparation).containsEntry("version", 5)
                .containsEntry("completed", true).containsEntry("memo", "기존 메모").containsEntry("date", "2029-11-25");
        assertThat(jdbc.update("""
                INSERT INTO upgrade_v9.personal_tasks (id, owner_id, title) VALUES (?, ?, '첫 할 일'), (?, ?, '둘째 할 일')
                """, UUID.randomUUID(), owner, UUID.randomUUID(), owner)).isEqualTo(2);

        Flyway.configure().dataSource(dataSource).schemas("upgrade_v9").target("12").load().migrate();
        var coordination = Flyway.configure().dataSource(dataSource).schemas("upgrade_v9").target("13").load().migrate();
        assertThat(coordination.migrationsExecuted).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT p.version AS preparation_version, p.revoked_at IS NULL AS active, t.preparation_id,
                       t.version AS task_version, t.completed_at IS NOT NULL AS completed, t.memo
                FROM upgrade_v9.personal_tasks t JOIN upgrade_v9.preparations p ON p.id = t.preparation_id
                WHERE t.id = ?
                """, task)).containsEntry("preparation_version", 1).containsEntry("active", true)
                .containsEntry("preparation_id", preparation).containsEntry("task_version", 5)
                .containsEntry("completed", true).containsEntry("memo", "기존 메모");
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

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v3").target("4").load().migrate();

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
    void upgradesFromV4AndPreservesTheExistingMeetingAndPreparation() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v4").target("4").load().migrate();
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID preparation = UUID.randomUUID();
        jdbc.update("INSERT INTO upgrade_v4.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v4.meetings (id, team_id, title, status)
                VALUES (?, ?, '기존 회차', 'UNSCHEDULED')
                """, meeting, team);
        jdbc.update("""
                INSERT INTO upgrade_v4.preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '기존 준비', 'MEETING_START', 0)
                """, preparation, team, meeting);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v4").target("5").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("5");
        assertThat(jdbc.queryForMap("""
                SELECT m.title AS meeting_title, p.title AS preparation_title
                FROM upgrade_v4.meetings m JOIN upgrade_v4.preparations p ON p.meeting_id = m.id
                WHERE m.id = ? AND p.id = ?
                """, meeting, preparation)).containsEntry("meeting_title", "기존 회차")
                .containsEntry("preparation_title", "기존 준비");
    }

    @Test
    void upgradesFromV5AndAllowsEachOwnerToKeepOneTaskPerExistingPreparation() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v5").target("5").load().migrate();
        UUID owner = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID preparation = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade_v5.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'first', '첫 사용자'), (?, 'https://issuer.example', 'second', '둘째 사용자')
                """, owner, otherOwner);
        jdbc.update("INSERT INTO upgrade_v5.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v5.meetings (id, team_id, title, status)
                VALUES (?, ?, '기존 회차', 'UNSCHEDULED')
                """, meeting, team);
        jdbc.update("""
                INSERT INTO upgrade_v5.preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '기존 준비', 'MEETING_START', 0)
                """, preparation, team, meeting);

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v5").target("6").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("6");
        assertThat(jdbc.queryForMap("""
                SELECT m.title AS meeting_title, p.title AS preparation_title
                FROM upgrade_v5.meetings m JOIN upgrade_v5.preparations p ON p.meeting_id = m.id
                WHERE m.id = ? AND p.id = ?
                """, meeting, preparation)).containsEntry("meeting_title", "기존 회차")
                .containsEntry("preparation_title", "기존 준비");
        String insertTask = """
                INSERT INTO upgrade_v5.personal_tasks (id, owner_id, preparation_id, title, planned_date)
                VALUES (?, ?, ?, '담은 제목', DATE '2026-12-02')
                """;
        assertThat(jdbc.update(insertTask, UUID.randomUUID(), owner, preparation)).isEqualTo(1);
        assertThat(jdbc.update(insertTask, UUID.randomUUID(), otherOwner, preparation)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insertTask, UUID.randomUUID(), owner, preparation))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(insertTask, UUID.randomUUID(), UUID.randomUUID(), preparation))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insertTask, UUID.randomUUID(), owner, UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void upgradesFromV6AndPreservesAccountMeetingTaskAndSessionReads() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v6").target("6").load().migrate();
        UUID account = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID preparation = UUID.randomUUID();
        String session = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO upgrade_v6.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'push-owner', '기존 계정')
                """, account);
        jdbc.update("INSERT INTO upgrade_v6.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v6.meetings (id, team_id, title, status)
                VALUES (?, ?, '기존 회차', 'UNSCHEDULED')
                """, meeting, team);
        jdbc.update("""
                INSERT INTO upgrade_v6.preparations (id, team_id, meeting_id, title, due_kind, position)
                VALUES (?, ?, ?, '기존 준비', 'MEETING_START', 0)
                """, preparation, team, meeting);
        jdbc.update("""
                INSERT INTO upgrade_v6.personal_tasks (id, owner_id, preparation_id, title, planned_date)
                VALUES (?, ?, ?, '기존 할 일', DATE '2026-12-04')
                """, UUID.randomUUID(), account, preparation);
        jdbc.update("""
                INSERT INTO upgrade_v6.spring_session (primary_id, session_id, creation_time, last_access_time,
                        max_inactive_interval, expiry_time, principal_name)
                VALUES (?, ?, 1000, 2000, 1800, 1802000, ?)
                """, session, session, account.toString());

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v6").target("7").load().migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("7");
        assertThat(jdbc.queryForMap("""
                SELECT a.display_name, t.title AS task_title, m.title AS meeting_title, s.push_logout_started
                FROM upgrade_v6.personal_tasks t
                JOIN upgrade_v6.accounts a ON a.id = t.owner_id
                JOIN upgrade_v6.preparations p ON p.id = t.preparation_id
                JOIN upgrade_v6.meetings m ON m.id = p.meeting_id
                JOIN upgrade_v6.spring_session s ON s.principal_name = a.id::text
                WHERE s.session_id = ?
                """, session)).containsEntry("display_name", "기존 계정")
                .containsEntry("task_title", "기존 할 일").containsEntry("meeting_title", "기존 회차")
                .containsEntry("push_logout_started", false);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_v6.push_subscriptions", Long.class)).isZero();
    }

    @Test
    void upgradesFromV7AndEnforcesOnePreferenceAndOneJobForTheSameAccount() {
        Flyway.configure().dataSource(dataSource).schemas("upgrade_v7").target("7").load().migrate();
        UUID account = UUID.randomUUID();
        UUID otherAccount = UUID.randomUUID();
        UUID team = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID subscription = UUID.randomUUID();
        UUID otherSubscription = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO upgrade_v7.accounts (id, oidc_issuer, oidc_subject, display_name)
                VALUES (?, 'https://issuer.example', 'first', '첫 계정'),
                       (?, 'https://issuer.example', 'second', '둘째 계정')
                """, account, otherAccount);
        jdbc.update("INSERT INTO upgrade_v7.teams (id, name) VALUES (?, '기존 팀')", team);
        jdbc.update("""
                INSERT INTO upgrade_v7.memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, membership, team, account);
        jdbc.update("""
                INSERT INTO upgrade_v7.meetings (id, team_id, title, status, starts_at)
                VALUES (?, ?, '기존 회차', 'SCHEDULED', '2030-01-01T11:00:00Z')
                """, meeting, team);
        jdbc.update("""
                INSERT INTO upgrade_v7.push_subscriptions
                    (id, account_id, endpoint, endpoint_digest, p256dh, auth, registered_session_id)
                VALUES (?, ?, 'https://push.example/first', sha256('first'::bytea), 'key', 'auth', ?),
                       (?, ?, 'https://push.example/second', sha256('second'::bytea), 'key', 'auth', ?)
                """, subscription, account, UUID.randomUUID(), otherSubscription, otherAccount, UUID.randomUUID());

        var upgrade = Flyway.configure().dataSource(dataSource).schemas("upgrade_v7").target("8").load().migrate();
        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("8");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_v7.push_subscriptions", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM upgrade_v7.reminder_jobs", Long.class)).isZero();

        UUID preference = UUID.randomUUID();
        String insertPreference = """
                INSERT INTO upgrade_v7.reminder_preferences
                    (id, team_id, meeting_id, membership_id, account_id, enabled, updated_at)
                VALUES (?, ?, ?, ?, ?, TRUE, CURRENT_TIMESTAMP)
                """;
        assertThatThrownBy(() -> jdbc.update(insertPreference, preference, team, meeting, membership, otherAccount))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(insertPreference, preference, team, meeting, membership, account)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insertPreference, UUID.randomUUID(), team, meeting, membership, account))
                .isInstanceOf(DuplicateKeyException.class);

        String insertJob = """
                INSERT INTO upgrade_v7.reminder_jobs
                    (id, preference_id, meeting_id, account_id, schedule_revision, subscription_id, due_at)
                VALUES (?, ?, ?, ?, 1, ?, '2030-01-01T10:50:00Z')
                """;
        assertThatThrownBy(() -> jdbc.update(insertJob, UUID.randomUUID(), preference, meeting, account, otherSubscription))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insertJob, UUID.randomUUID(), preference, meeting, otherAccount,
                otherSubscription)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(insertJob, UUID.randomUUID(), preference, meeting, account, subscription)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insertJob, UUID.randomUUID(), preference, meeting, account, subscription))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void enforcesOneReactionPerReceivingTeamMember() {
        UUID sender = UUID.randomUUID(), recipient = UUID.randomUUID(), cheer = UUID.randomUUID();
        UUID author = UUID.randomUUID(), member = UUID.randomUUID();
        UUID authorAccount = insertAccount("https://issuer.example", "cheer-constraint-author");
        UUID memberAccount = insertAccount("https://issuer.example", "cheer-constraint-member");
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, '보낸 팀'), (?, '받은 팀')", sender, recipient);
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP), (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, author, sender, authorAccount, member, recipient, memberAccount);
        jdbc.update("""
                INSERT INTO team_cheers (id, sender, author, recipient, phrase, sent_at, sent_day)
                VALUES (?, ?, ?, ?, '응원해요', CURRENT_TIMESTAMP, CURRENT_DATE)
                """, cheer, sender, author, recipient);

        String insert = "INSERT INTO team_cheer_reactions (cheer_id, recipient, membership_id) VALUES (?, ?, ?)";
        assertThatThrownBy(() -> jdbc.update(insert, cheer, sender, author))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(insert, cheer, recipient, author))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.update(insert, cheer, recipient, member)).isOne();
        assertThatThrownBy(() -> jdbc.update(insert, cheer, recipient, member))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void enforcesSameTeamMaterialReferencesAndUniqueMeetingLinks() {
        UUID team = UUID.randomUUID();
        UUID otherTeam = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID otherMeeting = UUID.randomUUID();
        UUID material = UUID.randomUUID();
        UUID author = insertAccount("https://issuer.example", "material-constraint-author");
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, '자료 팀'), (?, '다른 팀')", team, otherTeam);
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP), (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), team, author, UUID.randomUUID(), otherTeam, author);
        jdbc.update("""
                INSERT INTO meetings (id, team_id, title, status)
                VALUES (?, ?, '첫 회차', 'UNSCHEDULED'), (?, ?, '다른 회차', 'UNSCHEDULED')
                """, meeting, team, otherMeeting, otherTeam);
        String insertMaterial = """
                INSERT INTO materials (id, team_id, source_meeting_id, kind, title, url, created_by)
                VALUES (?, ?, ?, 'TEMPLATE', '자료', 'https://example.test/template', ?)
                """;
        assertThat(jdbc.update(insertMaterial, material, team, meeting, author)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(insertMaterial, UUID.randomUUID(), team, otherMeeting, author))
                .isInstanceOf(DataIntegrityViolationException.class);

        String link = """
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                VALUES (?, ?, ?, ?)
                """;
        assertThat(jdbc.update(link, team, meeting, material, 0)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(link, team, meeting, material, 1))
                .isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(link, team, otherMeeting, material, 0))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(link, otherTeam, otherMeeting, material, 0))
                .isInstanceOf(DataIntegrityViolationException.class);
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

    @Test
    void rechecksSmallAndMediumAttributeBytesAfterChangeRemovalAndSessionRotation() {
        checkBytes(sessions);
    }

    private <S extends Session> void checkBytes(SessionRepository<S> store) {
        S first = store.createSession();
        for (int size : new int[]{64, 65, 205, 256, 257}) {
            // Java's serialization stream header and a short ASCII string take 7 bytes.
            first.setAttribute("attr" + size, "a".repeat(size - 7));
        }
        store.save(first);
        String old = first.getId();
        assertThat(jdbc.queryForList("""
                SELECT octet_length(a.attribute_bytes) FROM spring_session_attributes a
                JOIN spring_session s ON s.primary_id = a.session_primary_id
                WHERE s.session_id = ? ORDER BY 1
                """, Integer.class, old)).containsExactly(64, 65, 205, 256, 257);
        var warm = store.findById(old);
        for (int size : new int[]{64, 65, 205, 256, 257}) {
            assertThat(warm.<String>getAttribute("attr" + size)).isEqualTo("a".repeat(size - 7));
        }
        warm.setAttribute("attr65", "b".repeat(58));
        warm.removeAttribute("attr205");
        String current = warm.changeSessionId();
        store.save(warm);
        assertThat(store.findById(old)).isNull();
        var refreshed = store.findById(current);
        assertThat(refreshed.<String>getAttribute("attr65")).isEqualTo("b".repeat(58));
        assertThat(refreshed.<String>getAttribute("attr205")).isNull();
        assertThat(refreshed.<String>getAttribute("attr256")).isEqualTo("a".repeat(249));
        store.deleteById(current);
        assertThat(store.findById(current)).isNull();
    }

    @Test
    void overlappingRequestsCanBothSaveTheSameNewSessionAttribute() {
        saveOverlappingAttributes(sessions);
    }

    private <S extends Session> void saveOverlappingAttributes(SessionRepository<S> repository) {
        String id = saveSampleSession(repository);
        var first = repository.findById(id);
        var second = repository.findById(id);
        first.setAttribute("newAttribute", "first");
        second.setAttribute("newAttribute", "second");
        repository.save(first);
        repository.save(second);
        assertThat(repository.findById(id).<String>getAttribute("newAttribute")).isEqualTo("second");
        repository.deleteById(id);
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
