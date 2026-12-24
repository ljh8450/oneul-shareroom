package com.oneul.shareroom.meeting.live.infrastructure;

import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.oneul.shareroom.api.ApiFailure;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
                CREATE TABLE IF NOT EXISTS ai_team_roster_epochs(team_id uuid PRIMARY KEY, epoch bigint NOT NULL);
                CREATE TABLE IF NOT EXISTS recording_consents(
                    meeting_id uuid NOT NULL, membership_id uuid NOT NULL REFERENCES memberships,
                    allowed boolean NOT NULL, policy_version text NOT NULL, updated_at timestamptz NOT NULL DEFAULT now(),
                    PRIMARY KEY(meeting_id, membership_id));
                CREATE TABLE IF NOT EXISTS meeting_events(id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    team_id uuid, meeting_id uuid, kind varchar(10), resource_id uuid);
                TRUNCATE memberships, spring_session, spring_session_attributes, accounts, account_deletion_ledger,
                    visible_team_meetings, meeting_events, recording_consents, ai_team_roster_epochs RESTART IDENTITY;
                """);
        db.update("INSERT INTO visible_team_meetings VALUES (?, ?)", team, room);
        db.update("INSERT INTO ai_team_roster_epochs VALUES (?, 1)", team);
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
        for (var reader : readers) reader.expectConnected();
        var transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
        // Let any coalesced subscribe wakeup finish before measuring the isolated commit.
        Thread.sleep(150);
        db.execute("SELECT pg_stat_statements_reset()");
        transaction.executeWithoutResult(status -> {
            events.record(team, room, MeetingEvents.Kind.CHAT, UUID.randomUUID());
            status.setRollbackOnly();
        });
        events.checkConsents();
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

        Thread.sleep(150);
        db.execute("SELECT pg_stat_statements_reset()");
        db.update("""
                INSERT INTO recording_consents(meeting_id, membership_id, allowed, policy_version)
                VALUES (?, ?, true, 'test-policy')
                """, room, readers.getFirst().member);
        events.checkConsents();
        for (var reader : readers) reader.expectCheck();
        assertThat(snapshots()).isOne();
    }

    @Test
    void reconciliationRenewsAQuietStreamWithoutAConsentReadHintOrReplay() throws Exception {
        var reader = connect();
        reader.expectConnected();
        // Expire the emitter's 2.5 s renewal guard, then manually drive the usual 10 s task.
        Thread.sleep(2_700);
        events.reconcile();
        assertThat(reader.alive.poll(3, TimeUnit.SECONDS)).isEqualTo("event:consent\ndata:alive\n\n");
        assertThat(reader.messages).isEmpty();
    }

    @Test
    void committedRemoteConsentChangeOnlySignalsThatRoomAndNeverAdvancesTheEventCursor() throws Exception {
        UUID otherRoom = UUID.randomUUID();
        db.update("INSERT INTO visible_team_meetings VALUES (?, ?)", team, otherRoom);
        var author = connect(room, true);
        var peer = connect();
        var other = connect(otherRoom, true);
        for (var sink : new Sink[]{author, peer, other}) sink.expectConnected();

        var transaction = new TransactionTemplate(new JdbcTransactionManager(pool));
        transaction.executeWithoutResult(status -> {
            withdraw(author);
            status.setRollbackOnly();
        });
        events.checkConsents();
        assertThat(author.messages.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(peer.messages).isEmpty();
        assertThat(other.messages).isEmpty();

        // This independent writer never calls events.record or publishes an application event.
        withdraw(author);
        events.checkConsents();
        author.expectCheck();
        peer.expectCheck();
        events.checkConsents();
        assertThat(other.messages.poll(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(author.messages).isEmpty();
        assertThat(peer.messages).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM meeting_events", Integer.class)).isZero();
        events.record(team, room, MeetingEvents.Kind.CHAT, UUID.randomUUID());
        author.expect("id:1\nevent:change");
        peer.expect("id:1\nevent:change");
        assertThat(other.messages).isEmpty();
    }

    @Test
    void rosterChangeRechecksAnOldSubscriptionAndAllowsFreshRejoin() throws Exception {
        var peer = connect();
        var returning = connect();
        peer.expectConnected();
        returning.expectConnected();
        // Model a revoke/rejoin on the same membership between two observer ticks.
        db.update("UPDATE memberships SET joined_at = joined_at + interval '1 second' WHERE id = ?", returning.member);
        db.update("UPDATE ai_team_roster_epochs SET epoch = epoch + 2 WHERE team_id = ?", team);
        events.checkConsents();
        peer.expectCheck();
        returning.expectEnded();
        var fresh = (Sink) events.subscribe(team, room, returning.actor, returning.session, true);
        fresh.expectConnected();
        db.update("UPDATE ai_team_roster_epochs SET epoch = epoch + 1 WHERE team_id = ?", team);
        events.checkConsents();
        fresh.expectCheck();
        peer.expectCheck();
        assertThat(returning.messages).isEmpty();
    }

    @Test
    void invalidSessionAndHiddenMeetingCannotReceiveConsentHints() throws Exception {
        var active = connect(room, true);
        active.expectConnected();
        var invalid = (Sink) events.subscribe(team, room, active.actor, UUID.randomUUID().toString(), true);
        invalid.expectEnded();
        db.update("DELETE FROM visible_team_meetings WHERE id = ?", room);
        assertThatThrownBy(() -> events.subscribe(team, room, active.actor, active.session, true))
                .isInstanceOf(ApiFailure.class);
        withdraw(active);
        events.checkConsents();
        active.expectEnded();
        assertThat(invalid.messages).isEmpty();
    }

    @Test
    void stalledWriterRechecksRevocationBeforeReceivingAMissedConsentChange() throws Exception {
        var peer = connect(room, true);
        var slow = connect();
        peer.expectConnected();
        slow.expectConnected();
        slow.pause = new CountDownLatch(1);
        events.record(team, room, MeetingEvents.Kind.DRAFT, UUID.randomUUID());
        try {
            assertThat(slow.blocked.await(3, TimeUnit.SECONDS)).isTrue();
            peer.expect("id:1\nevent:change");
            withdraw(peer);
            events.checkConsents();
            peer.expectCheck();
            db.update("UPDATE memberships SET revoked_at = now() WHERE id = ?", slow.member);
            db.update("UPDATE ai_team_roster_epochs SET epoch = epoch + 1 WHERE team_id = ?", team);
            events.checkConsents();
            peer.expectCheck();
        } finally {
            slow.pause.countDown();
        }
        slow.expect("id:1\nevent:change");
        slow.expectEnded();
    }

    private void withdraw(Sink author) {
        assertThat(db.update("""
                UPDATE recording_consents SET allowed = false, updated_at = clock_timestamp()
                WHERE meeting_id = ? AND membership_id = ? AND allowed
                """, room, author.member)).isOne();
    }

    @Test
    void reconcilesCrossInstanceGapsAndDoesNotReplayToNewerReaders() throws Exception {
        var first = connect();
        first.expectConnected();
        db.update("""
                INSERT INTO meeting_events(team_id, meeting_id, kind, resource_id)
                SELECT ?, ?, 'STAGE', gen_random_uuid() FROM generate_series(1, 102)
                """, team, room);
        events.reconcile();
        for (int id = 1; id <= 102; id++) first.expect("id:" + id + "\nevent:change");
        var later = connect();
        later.expectConnected();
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
        for (var sink : new Sink[]{removed, deleted, ledger}) sink.expectConnected();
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
        for (var sink : new Sink[]{peer, slow, expired, rejoined, wrongUser, signingOut}) sink.expectConnected();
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
        for (int i = 1; i < 4; i++) events.subscribe(team, room, first.actor, sid, false);
        assertThatThrownBy(() -> events.subscribe(team, room, first.actor, sid, true))
                .isInstanceOf(com.oneul.shareroom.api.WriteBudgets.Limited.class);
        connect().expectConnected();
        first.expectConnected();
    }

    private Sink connect() {
        return connect(room, false);
    }

    private Sink connect(UUID target, boolean seedConsent) {
        UUID actor = UUID.randomUUID(), member = UUID.randomUUID();
        String session = UUID.randomUUID().toString();
        when(teams.requireMember(team, actor)).thenReturn(member);
        db.update("INSERT INTO accounts(id) VALUES (?)", actor);
        db.update("INSERT INTO memberships(id, account_id, team_id) VALUES (?, ?, ?)", member, actor, team);
        db.update("INSERT INTO spring_session(primary_id, session_id, principal_name) VALUES (?, ?, ?)",
                actor.toString(), session, actor.toString());
        db.update("INSERT INTO spring_session_attributes VALUES (?, 'SPRING_SECURITY_CONTEXT')", actor.toString());
        if (seedConsent) db.update("""
                INSERT INTO recording_consents(meeting_id, membership_id, allowed, policy_version)
                VALUES (?, ?, true, 'test-policy')
                """, target, member);
        var sink = (Sink) events.subscribe(team, target, actor, session, true);
        sink.actor = actor;
        sink.session = session;
        sink.member = member;
        return sink;
    }

    private static final class Sink extends SseEmitter {
        final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> alive = new LinkedBlockingQueue<>();
        final CountDownLatch blocked = new CountDownLatch(1);
        volatile CountDownLatch pause;
        UUID actor;
        UUID member;
        String session;

        @Override public void send(SseEventBuilder event) throws IOException {
            String data = event.build().stream().map(item -> item.getData().toString()).collect(Collectors.joining());
            if (data.startsWith(":")) return; // heartbeat
            if (data.equals("event:consent\ndata:alive\n\n")) {
                alive.add(data);
                return;
            }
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

        void expectConnected() throws InterruptedException {
            expect("event:ready");
            expectCheck();
        }

        void expectEnded() throws InterruptedException {
            expect("event:access-ended");
            assertThat(messages).isEmpty();
            assertThat(alive).isEmpty();
        }

        void expectCheck() throws InterruptedException {
            // Never put a decision, principal, room id or replay cursor in the hint.
            assertThat(messages.poll(3, TimeUnit.SECONDS)).isEqualTo("event:consent\ndata:check\n\n");
        }
    }
}
