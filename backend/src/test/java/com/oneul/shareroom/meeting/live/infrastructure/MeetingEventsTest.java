package com.oneul.shareroom.meeting.live.infrastructure;

import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.oneul.shareroom.team.application.TeamService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
@Timeout(30)
class MeetingEventsTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    final HikariDataSource pool = new HikariDataSource();
    final TeamService teams = mock(TeamService.class);
    final UUID team = UUID.randomUUID();
    final UUID room = UUID.randomUUID();
    JdbcTemplate db;
    MeetingEvents events;

    @BeforeEach
    void setup() {
        pool.setJdbcUrl(POSTGRES.getJdbcUrl());
        pool.setUsername(POSTGRES.getUsername());
        pool.setPassword(POSTGRES.getPassword());
        pool.setMaximumPoolSize(3);
        db = new JdbcTemplate(pool);
        db.execute("""
                CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
                CREATE TABLE IF NOT EXISTS accounts(id uuid PRIMARY KEY, deleted_at timestamptz);
                CREATE TABLE IF NOT EXISTS account_deletion_ledger(account_id uuid PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS memberships(id uuid PRIMARY KEY, account_id uuid, team_id uuid,
                    joined_at timestamptz DEFAULT now(), revoked_at timestamptz);
                CREATE TABLE IF NOT EXISTS spring_session(primary_id char(36) PRIMARY KEY,
                    session_id char(36) UNIQUE, principal_name varchar(100),
                    expiry_time bigint DEFAULT 9999999999999, push_logout_started boolean DEFAULT false);
                CREATE TABLE IF NOT EXISTS spring_session_attributes(session_primary_id char(36), attribute_name text);
                CREATE TABLE IF NOT EXISTS visible_team_meetings(team_id uuid, id uuid PRIMARY KEY);
                CREATE TABLE IF NOT EXISTS meeting_events(id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    team_id uuid, meeting_id uuid, kind varchar(10), resource_id uuid);
                TRUNCATE memberships, spring_session, spring_session_attributes, accounts, account_deletion_ledger,
                    visible_team_meetings, meeting_events RESTART IDENTITY;
                """);
        db.update("INSERT INTO visible_team_meetings VALUES (?, ?)", team, room);
        // Invoke reconcile explicitly to distinguish recovery from an after-commit notification.
        events = new MeetingEvents(db, teams) {
            @Override SseEmitter newEmitter() { return new Sink(); }
        };
    }

    @AfterEach
    void stop() {
        events.stop();
        pool.close();
    }

    @Test
    void oneSnapshotForOneHundredReadersAndNoWakeupOnRollback() throws Exception {
        var readers = new ArrayList<Sink>();
        for (int i = 0; i < 100; i++) readers.add(connect());
        for (var reader : readers) reader.expect("event:ready");
        var transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
        // Let any coalesced subscribe wakeup finish before measuring the isolated commit.
        Thread.sleep(150);
        db.execute("SELECT pg_stat_statements_reset()");
        transaction.executeWithoutResult(status -> {
            events.record(team, room, MeetingEvents.Kind.CHAT, UUID.randomUUID());
            status.setRollbackOnly();
        });
        assertThat(readers.getFirst().messages.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(snapshots()).isZero();
        transaction.executeWithoutResult(status -> {
            events.record(team, room, MeetingEvents.Kind.CHAT, UUID.randomUUID());
            events.record(team, room, MeetingEvents.Kind.FEEDBACK, UUID.randomUUID());
        });
        for (var reader : readers) {
            reader.expect("id:2\nevent:change");
            reader.expect("id:3\nevent:change");
        }
        assertThat(snapshots()).isOne();
    }

    @Test
    void reconcilesCrossInstanceGapsAndDoesNotReplayToNewerReaders() throws Exception {
        var first = connect();
        first.expect("event:ready");
        db.update("""
                INSERT INTO meeting_events(team_id, meeting_id, kind, resource_id)
                SELECT ?, ?, 'STAGE', gen_random_uuid() FROM generate_series(1, 102)
                """, team, room);
        events.reconcile();
        for (int id = 1; id <= 102; id++) first.expect("id:" + id + "\nevent:change");
        var later = connect();
        later.expect("event:ready");
        events.record(team, room, MeetingEvents.Kind.FEEDBACK, UUID.randomUUID());
        first.expect("id:103\nevent:change");
        later.expect("id:103\nevent:change");
        events.reconcile();
        assertThat(first.messages.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(later.messages).isEmpty();
    }

    @Test
    void rejectsRemovedSecurityContextsAndDeletedAccountsInAQuietRoom() throws Exception {
        var removed = connect();
        var deleted = connect();
        var ledger = connect();
        for (var sink : new Sink[]{removed, deleted, ledger}) sink.expect("event:ready");
        db.update("DELETE FROM spring_session_attributes WHERE session_primary_id = ?", removed.actor.toString());
        db.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", deleted.actor);
        db.update("INSERT INTO account_deletion_ledger(account_id) VALUES (?)", ledger.actor);
        events.reconcile();
        for (var sink : new Sink[]{removed, deleted, ledger}) sink.expect("event:access-ended");
    }

    @Test
    void slowWriterDoesNotBlockPeersAndItsMissedWakeupRechecksEveryGrant() throws Exception {
        var peer = connect();
        var slow = connect();
        var expired = connect();
        var rejoined = connect();
        var wrongUser = connect();
        var signingOut = connect();
        for (var sink : new Sink[]{peer, slow, expired, rejoined, wrongUser, signingOut}) sink.expect("event:ready");
        slow.pause = new CountDownLatch(1);
        events.record(team, room, MeetingEvents.Kind.DRAFT, UUID.randomUUID());
        assertThat(slow.blocked.await(3, TimeUnit.SECONDS)).isTrue();
        peer.expect("id:1");
        db.update("UPDATE memberships SET revoked_at = now() WHERE account_id = ?", slow.actor);
        db.update("UPDATE spring_session SET expiry_time = 0 WHERE principal_name = ?", expired.actor.toString());
        db.update("UPDATE memberships SET joined_at = joined_at + interval '1 second' WHERE account_id = ?", rejoined.actor);
        db.update("UPDATE spring_session SET principal_name = ? WHERE principal_name = ?",
                peer.actor.toString(), wrongUser.actor.toString());
        db.update("UPDATE spring_session SET push_logout_started = true WHERE principal_name = ?", signingOut.actor.toString());
        events.record(team, room, MeetingEvents.Kind.CHAT, UUID.randomUUID());
        peer.expect("id:2");
        slow.pause.countDown();
        for (var sink : new Sink[]{slow, expired, rejoined, wrongUser, signingOut}) {
            sink.expect("id:1");
            sink.expect("event:access-ended");
            assertThat(sink.messages).isEmpty();
        }
    }

    private int snapshots() {
        return db.queryForObject("SELECT coalesce(sum(calls), 0) FROM pg_stat_statements WHERE query LIKE 'WITH audience AS%'",
                Integer.class);
    }

    @Test
    void limitsConnectionsWithoutDisplacingOtherReaders() throws Exception {
        var first = connect();
        String sid = db.queryForObject("SELECT session_id FROM spring_session WHERE principal_name = ?",
                String.class, first.actor.toString());
        for (int i = 1; i < 4; i++) events.subscribe(team, room, first.actor, sid);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> events.subscribe(team, room, first.actor, sid))
                .isInstanceOf(com.oneul.shareroom.api.WriteBudgets.Limited.class);
        connect().expect("event:ready");
        first.expect("event:ready");
    }

    private Sink connect() {
        UUID actor = UUID.randomUUID(), member = UUID.randomUUID();
        String session = UUID.randomUUID().toString();
        when(teams.requireMember(team, actor)).thenReturn(member);
        db.update("INSERT INTO accounts(id) VALUES (?)", actor);
        db.update("INSERT INTO memberships(id, account_id, team_id) VALUES (?, ?, ?)", member, actor, team);
        db.update("INSERT INTO spring_session(primary_id, session_id, principal_name) VALUES (?, ?, ?)",
                actor.toString(), session, actor.toString());
        db.update("INSERT INTO spring_session_attributes VALUES (?, 'SPRING_SECURITY_CONTEXT')", actor.toString());
        var sink = (Sink) events.subscribe(team, room, actor, session);
        sink.actor = actor;
        return sink;
    }

    private static final class Sink extends SseEmitter {
        final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final CountDownLatch blocked = new CountDownLatch(1);
        volatile CountDownLatch pause;
        UUID actor;

        @Override public void send(SseEventBuilder event) throws IOException {
            String data = event.build().stream().map(item -> item.getData().toString()).collect(Collectors.joining());
            if (data.startsWith(":")) return; // heartbeat
            if (pause != null && data.contains("event:change")) {
                blocked.countDown();
                try {
                    if (!pause.await(5, TimeUnit.SECONDS)) throw new IOException("Slow peer timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            messages.add(data);
        }

        void expect(String prefix) throws InterruptedException {
            assertThat(messages.poll(3, TimeUnit.SECONDS)).startsWith(prefix);
        }
    }
}
