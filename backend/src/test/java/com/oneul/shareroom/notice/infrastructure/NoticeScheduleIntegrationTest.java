package com.oneul.shareroom.notice.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.notice.application.Notices;
import com.oneul.shareroom.notice.application.TeamNoticeAutomation;
import com.oneul.shareroom.push.application.DeliverySchedule;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"shareroom.notices.scheduler.enabled=false", "shareroom.ai.worker.enabled=false",
        "shareroom.push.worker.enabled=false", "spring.session.jdbc.cleanup-cron=-"})
class NoticeScheduleIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired JdbcTemplate db;
    @MockitoBean Clock clock;
    @MockitoSpyBean Notices notices;
    @MockitoSpyBean TeamNoticeAutomation automatic;

    @Test
    void idleTicksSkipPublicationAndNextTickFindsBothQueuesAtTheExactDueTime() {
        var schedule = new DeliverySchedule(db, clock, Optional.of(new NoticeSchedule(notices, automatic)),
                Optional.empty());
        var due = Instant.parse("2028-03-01T00:00:00Z");
        when(clock.instant()).thenReturn(due.minusNanos(1_000));
        var team = UUID.randomUUID();
        var member = UUID.randomUUID();
        var account = UUID.randomUUID();
        db.update("INSERT INTO teams(id,name) VALUES(?,'테스트')", team);
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'test','test','멤버')", account);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'MEMBER',?)",
                member, team, account, Timestamp.from(due.minusSeconds(60)));
        db.update("""
                INSERT INTO notice_dispatches(id,team_id,kind,title,body,deliver_at,status)
                VALUES(gen_random_uuid(),?,'TEAM','예약','본문',?,'PENDING')
                """, team, Timestamp.from(due));
        db.update("INSERT INTO team_notice_policies(team_id,scope,role_since) VALUES(?,'ALL',nextval('team_notice_generation'))", team);
        db.update("INSERT INTO team_notice_choices(membership_id,role_since) VALUES(?,nextval('team_notice_generation'))", member);
        db.update("""
                INSERT INTO meetings(id,team_id,title,status,starts_at)
                VALUES(gen_random_uuid(),?,'회차','SCHEDULED',?)
                """, team, Timestamp.from(due.plusSeconds(600)));

        schedule.tick();
        verify(automatic, never()).publishNext();
        verify(notices, never()).publishNext();

        when(clock.instant()).thenReturn(due);
        assertThat(DeliverySchedule.readDue(db, clock).automatic()).isTrue();
        assertThat(DeliverySchedule.readDue(db, clock).manual()).isTrue();
        schedule.tick();
        assertThat(DeliverySchedule.readDue(db, clock).automatic()).isFalse();
        assertThat(DeliverySchedule.readDue(db, clock).manual()).isFalse();
        assertThat(db.queryForObject("SELECT count(*) FROM notice_recipients WHERE membership_id=?", Integer.class, member))
                .isEqualTo(2);

        db.update("UPDATE meetings SET starts_at=?,schedule_revision=schedule_revision+1 WHERE team_id=?",
                Timestamp.from(due.plusSeconds(900)), team);
        when(clock.instant()).thenReturn(due.plusSeconds(899));
        assertThat(DeliverySchedule.readDue(db, clock).automatic()).isTrue();
        when(clock.instant()).thenReturn(due.plusSeconds(900));
        assertThat(DeliverySchedule.readDue(db, clock).automatic()).isFalse();
        assertThat(automatic.publishNext()).isFalse();
    }
}
