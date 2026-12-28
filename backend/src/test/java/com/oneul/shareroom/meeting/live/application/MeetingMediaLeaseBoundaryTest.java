package com.oneul.shareroom.meeting.live.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.live.application.MeetingMedia.Access;
import com.oneul.shareroom.meeting.live.application.MeetingMedia.Peer;
import com.oneul.shareroom.meeting.live.application.MeetingMedia.Source;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@DirtiesContext
@Transactional
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "google.client.id=false", "spring.session.jdbc.cleanup-cron=-",
        "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false",
        "shareroom.ai.worker.enabled=false", "shareroom.ai.base-url=http://127.0.0.1:1",
        "shareroom.media.stun=", "shareroom.media.turn=", "shareroom.media.secret=",
        "shareroom.media.relay-only=false", "SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174"})
class MeetingMediaLeaseBoundaryTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12").withReuse(false);

    private static final Instant START = Instant.parse("2030-01-01T01:00:00Z");
    private final UUID team = UUID.randomUUID();
    private final UUID meeting = UUID.randomUUID();
    private final UUID member = UUID.randomUUID();
    private final UUID leader = UUID.randomUUID();
    @Autowired JdbcTemplate db;
    @Autowired MeetingMedia media;

    @BeforeEach
    void isolatedClock() {
        // Production uses the PostgreSQL wall clock. Bind the installed view's unchanged SQL
        // and service queries to one transaction-local clock on this disposable connection.
        String view = db.queryForObject(
                "SELECT pg_get_viewdef('public.active_meeting_media_peers'::regclass)", String.class);
        assertThat(view).contains("clock_timestamp()").doesNotContain("pg_catalog.clock_timestamp()");
        db.execute("CREATE SCHEMA lease_fixture");
        db.execute("""
                CREATE FUNCTION lease_fixture.clock_timestamp() RETURNS timestamptz
                LANGUAGE SQL VOLATILE AS $$ SELECT current_setting('lease_fixture.at')::timestamptz $$
                """);
        db.execute("SET LOCAL search_path = lease_fixture, pg_catalog, public");
        at(START);
        db.execute("CREATE TEMP VIEW active_meeting_media_peers AS " + view);
        db.update("INSERT INTO teams(id,name) VALUES(?,'fixture')", team);
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'fixture','UNSCHEDULED')", meeting, team);
        addMember(leader, "LEADER");
        addMember(member, "MEMBER");
    }

    private void at(Instant instant) {
        db.queryForObject("SELECT set_config('lease_fixture.at', ?, true)", String.class, instant.toString());
        assertThat(db.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant()).isEqualTo(instant);
    }

    private void addMember(UUID account, String role) {
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'guest')",
                account, account.toString());
        db.update("""
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                VALUES(gen_random_uuid(),?,?,?,?)
                """, team, account, role, Timestamp.from(START.minusSeconds(60)));
    }

    private Access login(UUID account) {
        String session = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO spring_session(primary_id,session_id,creation_time,last_access_time,
                                           max_inactive_interval,expiry_time,principal_name)
                VALUES(?,?,?,?,3600,?,?)
                """, UUID.randomUUID().toString(), session, START.toEpochMilli(), START.toEpochMilli(),
                START.plusSeconds(3600).toEpochMilli(), account.toString());
        return new Access(team, meeting, null, account, session);
    }

    private Instant expires(UUID id) {
        return db.queryForObject("SELECT expires_at FROM meeting_media_peers WHERE id=?", Timestamp.class, id).toInstant();
    }

    private boolean active(UUID peer) {
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM active_meeting_media_peers WHERE id=?)",
                Boolean.class, peer);
    }

    private void notFound(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOf(ApiFailure.class)
                .hasMessage(new ApiFailure(ApiFailure.Reason.NOT_FOUND).getMessage());
    }

    private void signal(Access room, UUID from, UUID to) {
        String type = from.toString().compareTo(to.toString()) < 0 ? "offer" : "answer";
        media.signal(room, from, to, type, "synthetic description");
    }

    @Test
    void threePublishersKeepIndependentScreenSlotsAcrossExpiryAndHandoff() {
        UUID third = UUID.randomUUID(), fourth = UUID.randomUUID();
        addMember(third, "MEMBER");
        addMember(fourth, "MEMBER");
        var a = login(leader);
        var b = login(member);
        var c = login(third);
        var d = login(fourth);
        var one = media.join(a, UUID.randomUUID()).selfId();
        media.publish(a, one, Source.SCREEN, true);
        at(START.plusSeconds(1));
        var two = media.join(b, UUID.randomUUID()).selfId();
        var three = media.join(c, UUID.randomUUID()).selfId();
        var four = media.join(d, UUID.randomUUID()).selfId();
        String grant = media.startNativeScreen(b, two);
        media.publish(c, three, Source.SCREEN, true);
        media.publish(a, one, Source.SCREEN, true);
        media.publish(d, four, Source.CAMERA, true);
        assertThatThrownBy(() -> media.startNativeScreen(d, four)).isInstanceOf(ApiFailure.class)
                .hasMessage(new ApiFailure(ApiFailure.Reason.SCREEN_IN_USE).getMessage());
        assertThat(media.sync(d, four, 0).peers()).filteredOn(Peer::screen).extracting(Peer::id)
                .containsExactlyInAnyOrder(one, two, three);
        at(START.plusSeconds(20));
        media.publish(d, four, Source.SCREEN, true);
        var current = media.sync(d, four, 0);
        assertThat(current.peers()).filteredOn(Peer::screen).extracting(Peer::id)
                .containsExactlyInAnyOrder(two, three, four);
        assertThat(current.peers()).filteredOn(Peer::camera).extracting(Peer::id).containsExactly(four);
        media.checkNativeScreen(grant, true);
        assertThat(media.sync(d, four, 0).peers()).filteredOn(Peer::screen).extracting(Peer::id)
                .containsExactlyInAnyOrder(three, four);
    }

    @Test
    void beforeTwentySeconds() {
        checkBoundary(19_999_999, true);
    }

    @Test
    void exactlyTwentySeconds() {
        checkBoundary(20_000_000, false);
    }

    @Test
    void afterTwentySeconds() {
        checkBoundary(20_000_001, false);
    }

    private void checkBoundary(int elapsedUs, boolean valid) {
        // Separate sessions keep the sync and leave checks from moving the admission deadline.
        var presenter = login(member);
        var exiting = login(member);
        var renewing = login(member);
        var observer = login(leader);
        UUID key = UUID.randomUUID();
        UUID old = media.join(presenter, key).selfId();
        UUID ending = media.join(exiting, UUID.randomUUID()).selfId();
        UUID heartbeat = media.join(renewing, UUID.randomUUID()).selfId();
        assertThat(expires(old)).isEqualTo(START.plusSeconds(20));
        var grant = media.startNativeScreen(presenter, old);
        media.publish(presenter, old, Source.CAMERA, true);
        media.publish(presenter, old, Source.MICROPHONE, true);
        at(START.plusSeconds(1));
        UUID viewer = media.join(observer, UUID.randomUUID()).selfId();
        signal(presenter, old, viewer);
        assertThat(media.sync(observer, viewer, 0).signals()).hasSize(1);
        media.leave(exiting, old);
        assertThat(active(old)).isTrue();
        notFound(() -> media.sync(exiting, old, 0));

        Instant instant = START.plusNanos(elapsedUs * 1_000L);
        at(instant);
        assertThat(active(old)).isEqualTo(valid);
        assertThat(active(ending)).isEqualTo(valid);
        var seen = media.sync(observer, viewer, 0);
        assertThat(seen.signals()).hasSize(valid ? 1 : 0);
        assertThat(seen.peers().stream().filter(Peer::screen).count()).isEqualTo(valid ? 1 : 0);
        media.leave(exiting, ending);
        assertThat(active(ending)).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM meeting_media_peers WHERE id=?", Integer.class, ending))
                .isEqualTo(valid ? 0 : 1);
        if (valid) {
            assertThat(media.sync(renewing, heartbeat, 0).selfId()).isEqualTo(heartbeat);
            assertThat(expires(heartbeat)).isEqualTo(instant.plusSeconds(20));
        } else {
            notFound(() -> media.sync(renewing, heartbeat, 0));
            notFound(() -> media.checkNativeScreen(grant, false));
        }
        var replay = media.join(presenter, key);
        boolean reused = replay.selfId().equals(old);
        assertThat(reused).isEqualTo(valid);
        if (valid) assertThat(expires(old)).isEqualTo(START.plusSeconds(20));
        var replacement = valid ? media.join(presenter, UUID.randomUUID()) : replay;
        UUID current = replacement.selfId();
        assertThat(current).isNotEqualTo(old);
        assertThat(expires(current)).isEqualTo(instant.plusSeconds(20));
        assertThat(replacement.peers()).noneMatch(Peer::screen);
        var self = replacement.peers().stream().filter(p -> p.id().equals(current)).findFirst().orElseThrow();
        assertThat(self.camera() || self.microphone()).isFalse();
        notFound(() -> media.sync(presenter, old, 0));
        notFound(() -> signal(presenter, old, viewer));
        notFound(() -> signal(observer, viewer, old));
        notFound(() -> media.checkNativeScreen(grant, false));
        assertThat(media.sync(observer, viewer, 0).signals()).isEmpty();
        media.publish(observer, viewer, Source.SCREEN, true);
        notFound(() -> media.checkNativeScreen(grant, true));
        media.leave(presenter, old);
        var remaining = media.sync(presenter, current, 0);
        assertThat(remaining.peers()).filteredOn(Peer::screen).extracting(Peer::id).containsExactly(viewer);
        media.leave(presenter, current);
        media.leave(presenter, current);
        assertThat(active(current)).isFalse();
        assertThat(active(viewer)).isTrue();
        media.expire();
        assertThat(db.queryForObject("SELECT count(*) FROM native_screen_grants", Integer.class)).isZero();
        System.out.printf(Locale.ROOT, "CALL_LEASE {\"elapsedUs\":%d,\"active\":%b,\"sameKeyReused\":%b,"
                + "\"oldSignalRejected\":true,\"oldGrantRejected\":true,\"leaveIsolated\":true}%n",
                elapsedUs, valid, reused);
    }
}
