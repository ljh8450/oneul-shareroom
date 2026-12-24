package com.oneul.shareroom.push.infrastructure;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.oneul.shareroom.ShareroomApplication;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.chat.ChatService;
import com.oneul.shareroom.notice.application.FriendCheer;
import com.oneul.shareroom.push.application.DeliverySchedule;
import com.oneul.shareroom.push.application.InteractionPushWorker;
import com.oneul.shareroom.push.application.MeetingReminders;
import com.oneul.shareroom.push.application.NoticePushWorker;
import com.oneul.shareroom.push.application.PersonalPushWorker;
import com.oneul.shareroom.push.application.PersonalReminders;
import com.oneul.shareroom.push.application.PushSubscriptions;
import com.oneul.shareroom.push.application.ReminderWorker;
import com.oneul.shareroom.team.application.TeamService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.AUTH;
import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.PRIVATE_KEY;
import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.PUBLIC_KEY;
import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.RECEIVER_KEY;
import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.SUBJECT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(classes = ShareroomApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false", "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false"})
class ReminderWorkerIntegrationTest {
    private static final Instant NOW = Instant.parse("2030-01-01T10:00:00Z");
    private static final String ENDPOINT = "https://fcm.googleapis.com/fcm/send/opaque-test-subscription";
    private static final AtomicInteger RESTART_REQUESTS = new AtomicInteger();

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ReminderJobs jobs;
    @Autowired private NoticePushJobs noticeJobs;
    @Autowired private ObjectMapper json;
    @MockitoBean private Clock clock;

    @BeforeEach
    void resetQueue() {
        jdbc.update("DELETE FROM reminder_jobs");
        jdbc.update("DELETE FROM notice_delivery_attempts");
        when(clock.instant()).thenReturn(NOW);
    }

    @Test
    void emptyPollDoesNotHideNewWorkOrARecoverableReminderLease() {
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isFalse();
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isFalse();
        var fixture = fixture(NOW.plusSeconds(120));
        jdbc.update("UPDATE reminder_jobs SET retry_after = ? WHERE id = ?",
                Timestamp.from(NOW.plusSeconds(1)), fixture.job());
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isFalse();
        when(clock.instant()).thenReturn(NOW.plusSeconds(1));
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isTrue();
        var first = jobs.claimNext().orElseThrow();
        when(clock.instant()).thenReturn(NOW.plusSeconds(31).minusNanos(1000));
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isFalse();
        when(clock.instant()).thenReturn(NOW.plusSeconds(31));
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isTrue();
        worker(request -> new WebPushSender.Response(201, null)).poll();
        assertThat(job(fixture).status()).isEqualTo("ACCEPTED");
        assertThat(jobs.beginAttempt(first)).isEmpty();
        assertThat(DeliverySchedule.readDue(jdbc, clock).meeting()).isFalse();
    }

    @Test
    void claimsOnceAcrossWorkersAndFencesTheOldTokenAfterTheLeaseExpires() throws Exception {
        var fixture = fixture(NOW.plusSeconds(120));
        ReminderJobs.Claim old;
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(jobs::claimNext);
            var second = workers.submit(jobs::claimNext);
            var firstResult = first.get(10, TimeUnit.SECONDS);
            var secondResult = second.get(10, TimeUnit.SECONDS);
            assertThat(firstResult.isPresent()).isNotEqualTo(secondResult.isPresent());
            old = firstResult.orElseGet(secondResult::orElseThrow);
        }
        assertThat(old.id()).isEqualTo(fixture.job());
        assertThat(jobs.beginAttempt(old)).isPresent();
        when(clock.instant()).thenReturn(NOW.plusSeconds(30).minusNanos(1000));
        assertThat(jobs.claimNext()).isEmpty();
        when(clock.instant()).thenReturn(NOW.plusSeconds(30));
        var replacement = jobs.claimNext().orElseThrow();
        assertThat(replacement.id()).isEqualTo(old.id());
        assertThat(replacement.token()).isNotEqualTo(old.token());
        assertThat(jobs.finish(old, ReminderJobs.Status.ACCEPTED, null, null, clock.instant())).isFalse();
        assertThat(jobs.beginAttempt(old)).isEmpty();
        worker(request -> new WebPushSender.Response(201, null)).process(replacement);
        assertThat(job(fixture)).isEqualTo(new JobState("ACCEPTED", 2, null, clock.instant(), null));
    }

    @Test
    void reminderLeaseCanBeReclaimedOneMicrosecondAfterExpiry() {
        fixture(NOW.plusSeconds(120));
        var old = jobs.claimNext().orElseThrow();
        when(clock.instant()).thenReturn(NOW.plusSeconds(30).plusNanos(1000));
        var replacement = jobs.claimNext().orElseThrow();
        assertThat(replacement.id()).isEqualTo(old.id());
        assertThat(jobs.finish(old, ReminderJobs.Status.ACCEPTED, null, null, clock.instant())).isFalse();
        assertThat(jobs.holdsLease(replacement)).isTrue();
    }

    @Test
    void aNewApplicationRecoversPendingAndExpiredLeaseJobsUsingTheSamePostgres() throws Exception {
        var interrupted = fixture(NOW.plusSeconds(90));
        var old = jobs.claimNext().orElseThrow();
        assertThat(jobs.beginAttempt(old)).isPresent();
        var pending = fixture(NOW.plusSeconds(90));
        RESTART_REQUESTS.set(0);
        // The second server starts with its own scheduler and the same committed PostgreSQL queue.
        try (var restarted = new SpringApplicationBuilder(ShareroomApplication.class, RestartProvider.class)
                .run("--server.port=0", "--google.client.id=false", "--spring.main.banner-mode=off",
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--shareroom.push.worker.enabled=true", "--SHAREROOM_VAPID_PUBLIC_KEY=" + PUBLIC_KEY,
                        "--SHAREROOM_VAPID_PRIVATE_KEY=" + PRIVATE_KEY, "--SHAREROOM_PUSH_SUBJECT=" + SUBJECT)) {
            assertThat(restarted.getBean(ReminderWorker.class)).isNotNull();
            Instant deadline = Instant.now().plusSeconds(8);
            while ((!job(interrupted).status().equals("ACCEPTED") || !job(pending).status().equals("ACCEPTED"))
                    && Instant.now().isBefore(deadline)) {
                Thread.sleep(20);
            }
            assertThat(job(interrupted)).isEqualTo(new JobState("ACCEPTED", 2, null, NOW.plusSeconds(30), null));
            assertThat(job(pending)).isEqualTo(new JobState("ACCEPTED", 1, null, NOW.plusSeconds(30), null));
            assertThat(RESTART_REQUESTS.get()).isEqualTo(2);
        }
    }

    @Test
    void rechecksScheduleTimeMembershipPreferenceAndSubscriptionAfterClaiming() throws Exception {
        var senderCalls = new AtomicInteger();
        var worker = worker(request -> {
            senderCalls.incrementAndGet();
            return new WebPushSender.Response(201, null);
        });
        var changes = new String[]{
                "UPDATE meetings SET schedule_revision = 2 WHERE id = ?",
                "UPDATE memberships SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?",
                "UPDATE reminder_preferences SET enabled = FALSE WHERE id = ?",
                "UPDATE push_subscriptions SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?"
        };
        for (int i = 0; i < changes.length; i++) {
            var fixture = fixture(NOW.plusSeconds(90));
            var claim = jobs.claimNext().orElseThrow();
            UUID id = switch (i) {
                case 0 -> fixture.meeting();
                case 1 -> fixture.membership();
                case 2 -> fixture.preference();
                default -> fixture.subscription();
            };
            jdbc.update(changes[i], id);
            worker.process(claim);
            assertThat(job(fixture)).isEqualTo(new JobState("CANCELED", 0, null, null, "NO_LONGER_ELIGIBLE"));
        }
        var started = fixture(NOW.plusSeconds(10));
        var earlierClaim = jobs.claimNext().orElseThrow();
        when(clock.instant()).thenReturn(NOW.plusSeconds(10));
        worker.process(earlierClaim);
        assertThat(job(started)).isEqualTo(new JobState("EXPIRED", 0, null, null, "MEETING_STARTED"));
        assertThat(senderCalls.get()).isZero();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void retriesTemporaryErrorsUntilStartAndKeepsProviderDetailsOutOfLogs(CapturedOutput output) {
        var fixture = fixture(NOW.plusSeconds(40));
        var times = new AtomicInteger();
        var worker = worker(request -> {
            return switch (times.incrementAndGet()) {
                case 1 -> throw new IOException(ENDPOINT + " " + RECEIVER_KEY + " " + AUTH + " " + PRIVATE_KEY);
                case 2 -> new WebPushSender.Response(503, "12");
                default -> new WebPushSender.Response(429, "30");
            };
        });
        worker.poll();
        assertThat(job(fixture)).isEqualTo(new JobState("PENDING", 1, NOW.plusSeconds(5), null, "NETWORK_ERROR"));
        when(clock.instant()).thenReturn(NOW.plusSeconds(4));
        worker.poll();
        assertThat(times.get()).isEqualTo(1);
        when(clock.instant()).thenReturn(NOW.plusSeconds(5));
        worker.poll();
        assertThat(job(fixture)).isEqualTo(new JobState("PENDING", 2, NOW.plusSeconds(17), null, "HTTP_503"));
        when(clock.instant()).thenReturn(NOW.plusSeconds(17));
        worker.poll();
        assertThat(job(fixture)).isEqualTo(new JobState("EXPIRED", 3, null, null, "HTTP_429"));
        assertThat(output.getAll()).doesNotContain(ENDPOINT, RECEIVER_KEY, AUTH, PRIVATE_KEY, "vapid t=");
    }

    @Test
    void expiresAnUnchangedSubscriptionAndCancelsOnlyItsOtherPendingJobs() {
        var expired = fixture(NOW.plusSeconds(90));
        var sibling = meetingFor(expired.account(), expired.subscription(), NOW.plusSeconds(180), NOW.plusSeconds(30));
        var other = fixture(NOW.plusSeconds(90));
        jdbc.update("UPDATE reminder_jobs SET due_at = ? WHERE id = ?", Timestamp.from(NOW.plusSeconds(30)), other.job());
        worker(request -> new WebPushSender.Response(410, null)).poll();
        assertThat(job(expired)).isEqualTo(new JobState("FAILED", 1, null, null, "HTTP_410"));
        assertThat(job(sibling).status()).isEqualTo("CANCELED");
        assertThat(job(other).status()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM push_subscriptions WHERE id = ?",
                Timestamp.class, expired.subscription())).isEqualTo(Timestamp.from(NOW));
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM push_subscriptions WHERE id = ?",
                Timestamp.class, other.subscription())).isNull();
    }

    @Test
    void anOldExpiryResponseCannotRevokeARefreshOrAnotherWorkersClaim() throws Exception {
        var refreshed = fixture(NOW.plusSeconds(90));
        var worker = worker(request -> {
            jdbc.update("UPDATE push_subscriptions SET updated_at = ? WHERE id = ?",
                    Timestamp.from(NOW.plusMillis(1)), refreshed.subscription());
            return new WebPushSender.Response(404, null);
        });
        worker.process(jobs.claimNext().orElseThrow());
        assertThat(job(refreshed)).isEqualTo(new JobState("PENDING", 1, NOW, null, "SUBSCRIPTION_REFRESHED"));
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM push_subscriptions WHERE id = ?",
                Timestamp.class, refreshed.subscription())).isNull();

        var earlier = jobs.claimNext().orElseThrow();
        worker(request -> {
            when(clock.instant()).thenReturn(NOW.plusSeconds(30));
            var replacement = jobs.claimNext().orElseThrow();
            try {
                worker(retried -> new WebPushSender.Response(201, null)).process(replacement);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Mock replacement worker interrupted");
            }
            return new WebPushSender.Response(410, null);
        }).process(earlier);
        assertThat(job(refreshed)).isEqualTo(new JobState("ACCEPTED", 3, null, NOW.plusSeconds(30), null));
        assertThat(jdbc.queryForObject("SELECT revoked_at FROM push_subscriptions WHERE id = ?",
                Timestamp.class, refreshed.subscription())).isNull();
    }

    private ReminderWorker worker(WebPushSender.Transport transport) {
        return new ReminderWorker(jobs, new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, transport),
                clock);
    }

    @Test
    void recordsNoticeProviderAcceptanceIndependentlyOfReadAndSkipsRevokedRecipients() {
        var active = fixture(NOW.plusSeconds(120));
        var revoked = fixture(NOW.plusSeconds(120));
        UUID activeAttempt = noticeAttempt(active);
        UUID revokedAttempt = noticeAttempt(revoked);
        jdbc.update("UPDATE memberships SET revoked_at = ? WHERE id = ?", Timestamp.from(NOW), revoked.membership());
        var calls = new AtomicInteger();
        var sender = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            calls.incrementAndGet();
            assertThat(request.uri().getPath()).endsWith(active.subscription().toString());
            assertThat(request.headers().firstValue("Content-Encoding")).contains("aes128gcm");
            return new WebPushSender.Response(201, null);
        });
        var worker = new NoticePushWorker(noticeJobs, sender);
        worker.poll();
        worker.poll();
        assertThat(calls.get()).isEqualTo(1);
        assertThat(noticeStatus(activeAttempt)).isEqualTo("ACCEPTED");
        assertThat(noticeStatus(revokedAttempt)).isEqualTo("CANCELED");
        assertThat(jdbc.queryForObject("""
                SELECT r.read_at FROM notice_recipients r JOIN notice_delivery_attempts a ON a.recipient_id = r.id
                WHERE a.id = ?
                """, Timestamp.class, activeAttempt)).isNull();
    }

    @Test
    void recordsUncertainNoticeDeliveryWithoutSendingAgain() {
        UUID attempt = noticeAttempt(fixture(NOW.plusSeconds(120)));
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isTrue();
        assertThat(noticeJobs.claim()).contains(attempt);
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isFalse();
        when(clock.instant()).thenReturn(NOW.plusSeconds(60).plusNanos(1000));
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isTrue();
        new NoticePushWorker(noticeJobs, null).poll();
        assertThat(noticeStatus(attempt)).isEqualTo("UNKNOWN");
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isFalse();
    }

    @Test
    void anExpiredPendingNoticeStillTriggersCleanup() {
        UUID attempt = noticeAttempt(fixture(NOW.plusSeconds(120)));
        when(clock.instant()).thenReturn(NOW.plusSeconds(86_400));
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isTrue();
        new NoticePushWorker(noticeJobs, null).poll();
        assertThat(noticeStatus(attempt)).isEqualTo("FAILED");
        assertThat(DeliverySchedule.readDue(jdbc, clock).notice()).isFalse();
    }

    private UUID noticeAttempt(Fixture fixture) {
        UUID team = jdbc.queryForObject("SELECT team_id FROM meetings WHERE id = ?", UUID.class, fixture.meeting());
        UUID dispatch = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO notice_dispatches (id, team_id, meeting_id, kind, title, body, deliver_at, status)
                VALUES (?, ?, ?, 'TEAM', '제목', '비공개 내용', ?, 'PUBLISHED')
                """, dispatch, team, fixture.meeting(), Timestamp.from(NOW));
        UUID recipient = jdbc.queryForObject("""
                INSERT INTO notice_recipients (team_id, dispatch_id, membership_id, created_at)
                VALUES (?, ?, ?, ?) RETURNING id
                """, UUID.class, team, dispatch, fixture.membership(), Timestamp.from(NOW));
        return jdbc.queryForObject("""
                INSERT INTO notice_delivery_attempts (recipient_id, subscription_id, subscription_updated_at, queued_at)
                SELECT ?, s.id, s.updated_at, ? FROM push_subscriptions s WHERE s.id = ? RETURNING id
                """, UUID.class, recipient, Timestamp.from(NOW), fixture.subscription());
    }

    private String noticeStatus(UUID id) {
        return jdbc.queryForObject("SELECT status FROM notice_delivery_attempts WHERE id = ?", String.class, id);
    }

    @Autowired private PersonalReminders personal;
    @Autowired private PersonalPushJobs personalJobs;
    @Autowired private MeetingReminders locks;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;
    @Autowired private PushSubscriptions subscriptions;

    @Test
    void personalDeliveryFollowsEditsSnoozeCancellationAndDeviceRevocation() {
        var device = fixture(NOW.plusSeconds(300));
        UUID owner = device.account();
        UUID event = UUID.randomUUID();
        var kind = PersonalReminders.Kind.PERSONAL_EVENT;
        jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'개인 약속',?)",
                event, owner, Timestamp.from(NOW.plusSeconds(100)));
        var preferences = personal.set(owner,kind,event,true,NOW.plusSeconds(10));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> personal.open(UUID.randomUUID(),preferences.id()))
                .isInstanceOf(com.oneul.shareroom.api.ApiFailure.class);
        jdbc.update("UPDATE personal_events SET starts_at=? WHERE id=?",Timestamp.from(NOW.plusSeconds(120)),event);
        assertThat(personal.open(owner,preferences.id()).reminder().remindAt()).isEqualTo(NOW.plusSeconds(30));
        AtomicInteger calls = new AtomicInteger();
        var sender = new WebPushSender(PUBLIC_KEY,PRIVATE_KEY,SUBJECT,json,clock,request -> {
            assertThat(request.uri().toString()).endsWith(device.subscription().toString());
            calls.incrementAndGet();
            return new WebPushSender.Response(201,null);
        });
        var worker = new PersonalPushWorker(personalJobs, sender);
        when(clock.instant()).thenReturn(NOW.plusSeconds(10));
        worker.poll();
        assertThat(calls).hasValue(0);
        personal.set(owner,kind,event,true,NOW.plusSeconds(45));
        when(clock.instant()).thenReturn(NOW.plusSeconds(30));
        worker.poll();
        assertThat(calls).hasValue(0);
        when(clock.instant()).thenReturn(NOW.plusSeconds(45));
        worker.poll();
        worker.poll();
        assertThat(calls).hasValue(1);
        assertThat(personal.open(owner,preferences.id()).reminder().status()).isEqualTo("DELIVERED");
        personal.set(owner,kind,event,false,null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> personal.open(owner,preferences.id()))
                .isInstanceOf(com.oneul.shareroom.api.ApiFailure.class);
        personal.set(owner,kind,event,true,NOW.plusSeconds(60));
        subscriptions.revoke(owner,device.subscription());
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        worker.poll();
        assertThat(calls).hasValue(1);
        jdbc.update("DELETE FROM personal_events WHERE id=?",event);
        assertThat(personal.list(owner)).isEmpty();
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void personalWindowIncludesDueTimeButExcludesTheExactExpiryAndBatchesAtTwenty() {
        var device = fixture(NOW.plusSeconds(300));
        var due = NOW.plusSeconds(86400);
        for (int size=1; size<=21; size++) {
            var event = UUID.randomUUID();
            jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'fixture',?)",
                    event, device.account(), Timestamp.from(due.plusSeconds(3600)));
            personal.set(device.account(), PersonalReminders.Kind.PERSONAL_EVENT, event, true, due);
            if (size == 1) {
                when(clock.instant()).thenReturn(due.minusNanos(1000));
                assertThat(personalJobs.due()).isEmpty();
                when(clock.instant()).thenReturn(due);
                assertThat(personalJobs.due()).hasSize(1);
                when(clock.instant()).thenReturn(due.plusSeconds(3600).minusNanos(1000));
                assertThat(personalJobs.due()).hasSize(1);
                when(clock.instant()).thenReturn(due.plusSeconds(3600));
                assertThat(personalJobs.due()).isEmpty();
            }
            if (size >= 19) {
                when(clock.instant()).thenReturn(due);
                assertThat(personalJobs.due()).hasSize(Math.min(size,20));
            }
            when(clock.instant()).thenReturn(NOW);
        }
        when(clock.instant()).thenReturn(due);
        var calls = new AtomicInteger();
        var worker = new PersonalPushWorker(personalJobs, new WebPushSender(PUBLIC_KEY, PRIVATE_KEY,
                SUBJECT, json, clock, request -> {
                    calls.incrementAndGet();
                    return new WebPushSender.Response(201, null);
                }));
        worker.poll();
        assertThat(calls.get()).isEqualTo(20);
        assertThat(personalJobs.due()).hasSize(1);
        worker.poll();
        assertThat(calls.get()).isEqualTo(21);
        assertThat(personalJobs.due()).isEmpty();
    }

    @Test
    void completingTasksAndSkippingRoutineEntriesCancelsPersonalReminders() {
        UUID owner=fixture(NOW.plusSeconds(300)).account(), task=UUID.randomUUID();
        jdbc.update("INSERT INTO personal_tasks(id,owner_id,title,due_at) VALUES(?,?,'할 일',?)",task,owner,Timestamp.from(NOW.plusSeconds(180)));
        personal.set(owner,PersonalReminders.Kind.TASK,task,true,NOW.plusSeconds(60));
        jdbc.update("UPDATE personal_tasks SET completed_at=? WHERE id=?",Timestamp.from(NOW),task);
        jdbc.update("UPDATE personal_tasks SET completed_at=NULL WHERE id=?",task);
        assertThat(personal.list(owner)).isEmpty();
        UUID template=UUID.randomUUID(),entry=UUID.randomUUID();
        jdbc.update("INSERT INTO routine_templates(id,owner_id,title,items) VALUES(?,?,'루틴','[]')",template,owner);
        jdbc.update("INSERT INTO routine_snapshots VALUES(?,'2030-01-01',?)",owner,template);
        jdbc.update("INSERT INTO routine_days VALUES(?,'2030-01-01',?)",owner,template);
        jdbc.update("""
                INSERT INTO routine_entries(id,owner_id,routine_date,template_id,routine_item_id,title,position,starts_local_time)
                VALUES(?,?,'2030-01-01',?,gen_random_uuid(),'운동',0,'21:00')
                """,entry,owner,template);
        var routine=personal.target(owner,PersonalReminders.Kind.ROUTINE_ENTRY,entry);
        assertThat(routine.anchor()).isEqualTo(Instant.parse("2030-01-01T12:00:00Z"));
        personal.set(owner,PersonalReminders.Kind.ROUTINE_ENTRY,entry,true,NOW.plusSeconds(60));
        jdbc.update("UPDATE routine_entries SET status='SKIPPED' WHERE id=?",entry);
        assertThat(personal.list(owner)).isEmpty();
    }

    @Test
    void personalPushReleasesPoolAndOwnerLockAndDoesNotReplayAnUncertainSend() throws Exception {
        var f = fixture(NOW.plusSeconds(300));
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'fixture',?)",
                event, f.account(), Timestamp.from(NOW.plusSeconds(40)));
        var reminder = personal.set(f.account(), PersonalReminders.Kind.PERSONAL_EVENT, event, true, NOW.plusSeconds(10));
        var due = Timestamp.from(NOW.plusSeconds(10));
        // Simulate an abandoned pre-send lease. It can safely be reclaimed at expiry.
        jdbc.update("INSERT INTO personal_reminder_deliveries VALUES(?,?,?,'PREPARING',?)",
                reminder.id(), f.subscription(), due, Timestamp.from(NOW.plusSeconds(20)));
        when(clock.instant()).thenReturn(NOW.plusSeconds(10));
        var calls = new AtomicInteger();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var released = new java.util.concurrent.CountDownLatch(1);
        var sender = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            calls.incrementAndGet();
            entered.countDown();
            if (!released.await(10, TimeUnit.SECONDS)) throw new AssertionError("provider timeout");
            throw new IOException("simulated loss of acknowledgement");
        });
        var worker = new PersonalPushWorker(personalJobs, sender);
        worker.poll();
        assertThat(calls).hasValue(0);
        when(clock.instant()).thenReturn(NOW.plusSeconds(20));
        try (var threads = Executors.newFixedThreadPool(2)) {
            var pending = threads.submit(worker::poll);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                // Acquiring the same account lock must finish while the provider is still waiting.
                threads.submit(() -> transactions.executeWithoutResult(tx -> locks.lockAccount(f.account())))
                        .get(2, TimeUnit.SECONDS);
                var pool = jdbc.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class);
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
                subscriptions.revoke(f.account(), f.subscription());
            } finally {
                released.countDown();
            }
            pending.get(5, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("SELECT outcome FROM personal_reminder_deliveries WHERE reminder_id=?",
                String.class, reminder.id())).isEqualTo("UNKNOWN");
        when(clock.instant()).thenReturn(NOW.plusSeconds(120));
        worker.poll();
        assertThat(calls).hasValue(1);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void personalConnectionFailureUsesTheExistingOneMinuteRetry() {
        var device = fixture(NOW.plusSeconds(300));
        var event = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'fixture',?)",
                event, device.account(), Timestamp.from(NOW.plusSeconds(120)));
        var reminder = personal.set(device.account(), PersonalReminders.Kind.PERSONAL_EVENT, event, true, NOW.plusSeconds(10));
        var calls = new AtomicInteger();
        var worker = new PersonalPushWorker(personalJobs, new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            if (calls.incrementAndGet() == 1) throw new ConnectException("refused");
            return new WebPushSender.Response(201,null);
        }));
        when(clock.instant()).thenReturn(NOW.plusSeconds(10));
        worker.poll();
        when(clock.instant()).thenReturn(NOW.plusSeconds(70).minusNanos(1000));
        worker.poll();
        assertThat(calls).hasValue(1);
        when(clock.instant()).thenReturn(NOW.plusSeconds(70));
        worker.poll();
        worker.poll();
        assertThat(calls).hasValue(2);
        assertThat(jdbc.queryForObject("SELECT outcome FROM personal_reminder_deliveries WHERE reminder_id=?",
                String.class, reminder.id())).isEqualTo("ACCEPTED");
    }

    @Test
    void lateGoneDoesNotRevokeARefreshedDevice() {
        var f = fixture(NOW.plusSeconds(300));
        var event = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'fixture',?)",
                event, f.account(), Timestamp.from(NOW.plusSeconds(80)));
        personal.set(f.account(), PersonalReminders.Kind.PERSONAL_EVENT, event, true, NOW.plusSeconds(60));
        when(clock.instant()).thenReturn(NOW.plusSeconds(60));
        var sender = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            jdbc.update("UPDATE push_subscriptions SET updated_at=? WHERE id=?", Timestamp.from(NOW.plusSeconds(61)), f.subscription());
            return new WebPushSender.Response(410, null);
        });
        new PersonalPushWorker(personalJobs, sender).poll();
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NULL FROM push_subscriptions WHERE id=?",
                Boolean.class, f.subscription())).isTrue();
    }

    @Autowired private com.oneul.shareroom.notice.application.TeamNoticeAutomation automation;

    @Test
    void optionalNoticesCoalesceChangesAndRecheckConsentBeforeProviderAcceptance() {
        var f = fixture(NOW.plusSeconds(1200));
        UUID team = jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?", UUID.class, f.meeting());
        jdbc.update("INSERT INTO team_notice_policies VALUES(?,'MEMBER',nextval('team_notice_generation'),nextval('team_notice_generation'),NULL)", team);
        jdbc.update("INSERT INTO team_notice_choices VALUES(?,nextval('team_notice_generation'),nextval('team_notice_generation'),NULL)", f.membership());
        assertThat(automation.publishNext()).isFalse();
        for (int seconds : new int[]{1000, 900}) {
            jdbc.update("UPDATE meetings SET starts_at=?,updated_at=?,schedule_revision=schedule_revision+1 WHERE id=?",
                    Timestamp.from(NOW.plusSeconds(seconds)),Timestamp.from(NOW),f.meeting());
        }
        assertThat(automation.publishNext()).isTrue();
        assertThat(automation.publishNext()).isFalse();
        UUID first=noticeJobs.claim().orElseThrow();
        assertThat(noticeJobs.device(first)).isPresent();
        jdbc.update("UPDATE team_notice_choices SET schedule_since=NULL WHERE membership_id=?",f.membership());
        assertThat(noticeJobs.authorized(first)).isFalse();
        jdbc.update("UPDATE team_notice_choices SET schedule_since=nextval('team_notice_generation') WHERE membership_id=?",f.membership());
        assertThat(noticeJobs.authorized(first)).isFalse();
        assertThat(automation.publishNext()).isFalse();

        when(clock.instant()).thenReturn(NOW.plusSeconds(300));
        jdbc.update("INSERT INTO preparations(id,team_id,meeting_id,title,assignee_membership_id,due_kind,position) VALUES(gen_random_uuid(),?,?,?,?,'MEETING_START',0)",
                team,f.meeting(),"역할별 읽기",f.membership());
        assertThat(automation.publishNext()).isTrue();
        assertThat(jdbc.queryForObject("SELECT body FROM current_team_notice_publications WHERE body LIKE '%역할별 읽기%'",String.class))
                .contains("멤버","역할별 읽기");
        var calls = new AtomicInteger();
        var sender = new WebPushSender(PUBLIC_KEY,PRIVATE_KEY,SUBJECT,json,clock,request -> {
            calls.incrementAndGet();
            return new WebPushSender.Response(201,null);
        });
        var worker = new NoticePushWorker(noticeJobs,sender);
        worker.poll();
        worker.poll();
        assertThat(calls).hasValue(1);
        jdbc.update("UPDATE meetings SET status='CANCELED',updated_at=?,schedule_revision=schedule_revision+1 WHERE id=?",
                Timestamp.from(clock.instant()),f.meeting());
        assertThat(automation.publishNext()).isTrue();
        assertThat(automation.publishNext()).isFalse();
        jdbc.update("UPDATE memberships SET revoked_at=? WHERE id=?", Timestamp.from(clock.instant()),f.membership());
        worker.poll();
        assertThat(calls).hasValue(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM team_notice_choices WHERE membership_id=?",Integer.class,f.membership())).isZero();
    }

    @Test
    void roleNoticeSharesAnExistingBasicDeviceJobWithoutAnAdditionalPush() throws InterruptedException {
        var f=fixture(NOW.plusSeconds(600));
        UUID team=jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?",UUID.class,f.meeting());
        jdbc.update("INSERT INTO team_notice_policies(team_id,scope,role_since) VALUES(?,'ALL',nextval('team_notice_generation'))",team);
        jdbc.update("INSERT INTO team_notice_choices(membership_id,role_since) VALUES(?,nextval('team_notice_generation'))",f.membership());
        assertThat(automation.publishNext()).isTrue();
        assertThat(automation.publishNext()).isFalse();
        assertThat(noticeJobs.claim()).isEmpty();
        var claim=jobs.claimNext().orElseThrow();
        var delivery=jobs.beginAttempt(claim).orElseThrow();
        assertThat(jobs.preparationRole(delivery)).isEqualTo("MEMBER");
        jdbc.update("UPDATE memberships SET role='LEADER' WHERE id=?",f.membership());
        assertThat(jobs.preparationRole(delivery)).isEqualTo("LEADER");
        jdbc.update("UPDATE team_notice_policies SET scope='MEMBER' WHERE team_id=?",team);
        assertThat(jobs.preparationRole(delivery)).isNull();
        worker(request -> new WebPushSender.Response(201,null)).process(claim);
        assertThat(job(f).status()).isEqualTo("ACCEPTED");
    }

    @Test
    void roleNoticeFallsBackWhenTheBasicReminderIsTurnedOff() {
        var f = fixture(NOW.plusSeconds(600));
        UUID team = jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?", UUID.class, f.meeting());
        jdbc.update("INSERT INTO team_notice_policies(team_id,scope,role_since) VALUES(?,'ALL',nextval('team_notice_generation'))", team);
        jdbc.update("INSERT INTO team_notice_choices(membership_id,role_since) VALUES(?,nextval('team_notice_generation'))", f.membership());
        assertThat(automation.publishNext()).isTrue();
        assertThat(noticeJobs.claim()).isEmpty();

        transactions.executeWithoutResult(status ->
                locks.setPreference(team, f.meeting(), f.membership(), f.account(), false, NOW));
        var calls = new AtomicInteger();
        var sender = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            calls.incrementAndGet();
            return new WebPushSender.Response(201, null);
        });
        var worker = new NoticePushWorker(noticeJobs, sender);
        worker.poll();
        worker.poll();
        assertThat(job(f).status()).isEqualTo("CANCELED");
        assertThat(calls).hasValue(1);

        transactions.executeWithoutResult(status ->
                locks.setPreference(team, f.meeting(), f.membership(), f.account(), true, NOW));
        worker(request -> {
            calls.incrementAndGet();
            return new WebPushSender.Response(201, null);
        }).poll();
        assertThat(job(f).error()).isEqualTo("ROLE_NOTICE_ACCEPTED");
        assertThat(job(f).attempts()).isZero();
        assertThat(calls).hasValue(1);
    }

    @Test
    void lateBasicReminderWaitsForTheRoleNoticeAndRecoversAfterFailure() {
        var f = fixture(NOW.plusSeconds(600));
        UUID team = jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?", UUID.class, f.meeting());
        jdbc.update("INSERT INTO team_notice_policies(team_id,scope,role_since) VALUES(?,'ALL',nextval('team_notice_generation'))", team);
        jdbc.update("INSERT INTO team_notice_choices(membership_id,role_since) VALUES(?,nextval('team_notice_generation'))", f.membership());
        transactions.executeWithoutResult(status ->
                locks.setPreference(team, f.meeting(), f.membership(), f.account(), false, NOW));
        assertThat(automation.publishNext()).isTrue();
        UUID attempt = noticeJobs.claim().orElseThrow();
        transactions.executeWithoutResult(status ->
                locks.setPreference(team, f.meeting(), f.membership(), f.account(), true, NOW));
        var basic = worker(request -> new WebPushSender.Response(201, null));
        basic.poll();
        assertThat(job(f).status()).isEqualTo("PENDING");
        assertThat(job(f).attempts()).isZero();
        noticeJobs.finish(attempt, NoticePushJobs.Status.FAILED, "REJECTED");
        when(clock.instant()).thenReturn(NOW.plusSeconds(3));
        basic.poll();
        assertThat(job(f).status()).isEqualTo("ACCEPTED");
        assertThat(job(f).attempts()).isOne();
    }

    @ParameterizedTest(name = "roleConnection-{index}")
    @ValueSource(booleans = {true,false})
    @org.springframework.transaction.annotation.Transactional
    void lateBasicReminderRunsOnlyIfTheRoleNoticeDefinitelyFailedToConnect(boolean unsent) {
        var f = fixture(NOW.plusSeconds(600));
        UUID team = jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?", UUID.class, f.meeting());
        jdbc.update("INSERT INTO team_notice_policies(team_id,scope,role_since) VALUES(?,'ALL',nextval('team_notice_generation'))", team);
        jdbc.update("INSERT INTO team_notice_choices(membership_id,role_since) VALUES(?,nextval('team_notice_generation'))", f.membership());
        locks.setPreference(team, f.meeting(), f.membership(), f.account(), false, NOW);
        assertThat(automation.publishNext()).isTrue();
        var notices = new AtomicInteger();
        var role = new NoticePushWorker(noticeJobs,
                new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
                    notices.incrementAndGet();
                    if (unsent) throw new HttpConnectTimeoutException("no connection");
                    throw new HttpTimeoutException("response lost");
                }));
        role.poll();
        role.poll();
        assertThat(notices).hasValue(1);
        assertThat(jdbc.queryForObject("""
                SELECT status || '/' || error_code FROM notice_delivery_attempts WHERE subscription_id=?
                """, String.class, f.subscription())).isEqualTo(unsent ? "FAILED/CONNECTION_FAILED" : "UNKNOWN/NETWORK_ERROR");

        locks.setPreference(team, f.meeting(), f.membership(), f.account(), true, NOW);
        var deliveries = new AtomicInteger();
        var basic = worker(request -> {
            deliveries.incrementAndGet();
            return new WebPushSender.Response(201, null);
        });
        basic.poll();
        basic.poll();
        assertThat(deliveries).hasValue(unsent ? 1 : 0);
        assertThat(job(f).status()).isEqualTo(unsent ? "ACCEPTED" : "CANCELED");
        if (!unsent) assertThat(job(f).error()).isEqualTo("ROLE_NOTICE_UNKNOWN");
    }

    @Test
    void closeoutAssignmentsFollowTheLatestPreparationAndPublishedMinutes() {
        var f=fixture(NOW.plusSeconds(7200));
        UUID team=jdbc.queryForObject("SELECT team_id FROM meetings WHERE id=?",UUID.class,f.meeting());
        var second=fixture(NOW.plusSeconds(7200));
        UUID replacement=UUID.randomUUID(), next=UUID.randomUUID(), prep=UUID.randomUUID(), draft=UUID.randomUUID();
        jdbc.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'MEMBER',CURRENT_TIMESTAMP)",replacement,team,second.account());
        jdbc.update("INSERT INTO team_notice_policies(team_id,scope,assignment_since) VALUES(?,'ALL',nextval('team_notice_generation'))",team);
        for (UUID member: java.util.List.of(f.membership(),replacement)) {
            jdbc.update("INSERT INTO team_notice_choices(membership_id,assignment_since) VALUES(?,nextval('team_notice_generation'))",member);
        }
        Instant now=Instant.now().plusSeconds(5);
        when(clock.instant()).thenReturn(now);
        jdbc.update("UPDATE meetings SET status='COMPLETED',completed_at=?,completed_by=?,summary='완료' WHERE id=?",
                Timestamp.from(now),f.account(),f.meeting());
        jdbc.update("INSERT INTO meetings(id,team_id,previous_meeting_id,title,status) VALUES(?,?,?,'후속 회차','UNSCHEDULED')",
                next,team,f.meeting());
        jdbc.update("""
                INSERT INTO preparations(id,team_id,meeting_id,title,assignee_membership_id,due_kind,position)
                VALUES(?,?,?,'회고 자료',?,'MEETING_START',0)
                """,prep,team,next,f.membership());
        jdbc.update("UPDATE preparations SET assignee_membership_id=?,version=version+1 WHERE id=?",replacement,prep);
        assertThat(automation.publishNext()).isTrue();
        assertThat(automation.publishNext()).isFalse();
        UUID attempt=noticeJobs.claim().orElseThrow();
        assertThat(noticeJobs.device(attempt).orElseThrow().subscription().endpoint()).endsWith(second.subscription().toString());
        jdbc.update("UPDATE preparations SET revoked_at=? WHERE id=?",Timestamp.from(now),prep);
        assertThat(noticeJobs.authorized(attempt)).isFalse();

        jdbc.update("INSERT INTO meeting_minutes_drafts(id,team_id,meeting_id,version,content) VALUES(?,?,?,2,'{}')",draft,team,f.meeting());
        for (int version:new int[]{2,3}) {
            jdbc.update("""
                    INSERT INTO minutes_publications(id,team_id,meeting_id,draft_id,draft_version,content,published_at)
                    VALUES(gen_random_uuid(),?,?,?,?,jsonb_build_object('title','회의록','assigneeMembershipId',?::text),?)
                    """,team,f.meeting(),draft,version,version==2?f.membership():replacement,Timestamp.from(now));
        }
        assertThat(automation.publishNext()).isTrue();
        assertThat(automation.publishNext()).isFalse();
        assertThat(noticeJobs.device(noticeJobs.claim().orElseThrow()).orElseThrow().subscription().endpoint())
                .endsWith(second.subscription().toString());
        assertThat(jdbc.queryForObject("SELECT publication_id FROM current_team_notice_publications WHERE body LIKE '%회의록%' LIMIT 1",UUID.class))
                .isEqualTo(jdbc.queryForObject("SELECT id FROM minutes_publications WHERE draft_id=? AND draft_version=3",UUID.class,draft));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void interactionPushUsesTheStoredFeatureEvenWhenChatTextLooksLikeAnInviteOrCheer(
            @Autowired ChatService chats, @Autowired TeamService teams) throws Exception {
        var author = fixture(NOW.plusSeconds(120));
        var receiver = fixture(NOW.plusSeconds(120));
        var transport = org.mockito.Mockito.mock(WebPushSender.class);
        var delivered = new java.util.ArrayList<PushMessage>();
        org.mockito.Mockito.when(transport.sendNotice(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.startsWith("notice-"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(PushMessage.class),
                org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class))).thenAnswer(call -> {
            WebPushSender.Subscription device = call.getArgument(0);
            PushMessage message = call.getArgument(3);
            java.util.function.BooleanSupplier allowed = call.getArgument(4);
            assertThat(allowed.getAsBoolean()).isTrue();
            assertThat(allowed.getAsBoolean()).isFalse();
            var target = message == PushMessage.FRIEND_ACCEPTED ? author : receiver;
            assertThat(device.endpoint()).endsWith(target.subscription().toString());
            delivered.add(message);
            return new WebPushSender.Result(WebPushSender.Outcome.ACCEPTED, null, null);
        });
        var worker = new InteractionPushWorker(jdbc, transport);
        java.util.function.Consumer<PushMessage> expect = expected -> {
            worker.poll();
            worker.poll();
            assertThat(delivered).containsExactly(expected);
            delivered.clear();
        };
        chats.request(author.account(), receiver.account());
        UUID friendship = chats.friends(author.account()).items().getFirst().id();
        expect.accept(PushMessage.FRIEND_REQUEST);
        chats.accept(receiver.account(), friendship);
        expect.accept(PushMessage.FRIEND_ACCEPTED);
        for (String text : java.util.List.of("✨ 응원해요", "🏆 달성을 축하해요", "테스트 팀 팀에 초대했어요.")) {
            chats.sendDirect(author.account(), friendship, UUID.randomUUID(), text, null);
            expect.accept(PushMessage.FRIEND_CHAT);
        }
        chats.cheer(author.account(), friendship, UUID.randomUUID(), FriendCheer.CHEER);
        expect.accept(PushMessage.FRIEND_CHEER);
        chats.cheer(author.account(), friendship, UUID.randomUUID(), FriendCheer.CONGRATS);
        expect.accept(PushMessage.FRIEND_CONGRATS);

        UUID team = jdbc.queryForObject("SELECT team_id FROM memberships WHERE id=?", UUID.class, author.membership());
        jdbc.update("UPDATE memberships SET role='LEADER' WHERE id=?", author.membership());
        teams.inviteFriend(team, author.account(), friendship, null, UUID.randomUUID());
        expect.accept(PushMessage.TEAM_INVITE);
        teams.acceptFriendInvitation(teams.detail(team, author.account()).activeInvitationId(), receiver.account());
        chats.sendTeam(author.account(), team, UUID.randomUUID(), "달성을 축하해요", null);
        expect.accept(PushMessage.TEAM_CHAT);
        jdbc.update("""
                INSERT INTO meeting_chat_messages(id,team_id,meeting_id,author_membership_id,body,created_at)
                VALUES(gen_random_uuid(),?,?,?,'응원해요',now())
                """, team, author.meeting(), author.membership());
        expect.accept(PushMessage.MEETING_CHAT);
        UUID member = teams.requireMember(team, receiver.account());
        for (String text : java.util.List.of("응원해요", "달성을 축하해요")) {
            jdbc.update("""
                    INSERT INTO team_cheers(id,sender,author,recipient,target,phrase,sent_at,sent_day)
                    VALUES(gen_random_uuid(),?,?,?,?,?,now(),current_date)
                    """, team, author.membership(), team, member, text);
            expect.accept(text.equals("응원해요") ? PushMessage.TEAM_CHEER : PushMessage.TEAM_CONGRATS);
        }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void interactionPushCoalescesUnreadMessagesAndRechecksRecipientAndDevice() throws Exception {
        var author = fixture(NOW.plusSeconds(120));
        var member = fixture(NOW.plusSeconds(120));
        var friendship = UUID.randomUUID();
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at,accepted_at) VALUES (?,?,?,now(),now())",friendship,author.account(),member.account());
        Runnable post = () -> jdbc.update("""
                INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                VALUES (?,?,?,'private',now())
                """,UUID.randomUUID(),friendship,author.account());
        var sender = org.mockito.Mockito.mock(WebPushSender.class);
        var calls = new AtomicInteger();
        org.mockito.Mockito.when(sender.sendNotice(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.startsWith("notice-"),org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(PushMessage.FRIEND_CHAT),
                org.mockito.ArgumentMatchers.any(java.util.function.BooleanSupplier.class))).thenAnswer(call -> {
            WebPushSender.Subscription device = call.getArgument(0);
            assertThat(device.endpoint()).endsWith(member.subscription().toString());
            java.util.function.BooleanSupplier allowed = call.getArgument(4);
            int attempt = calls.incrementAndGet();
            if (attempt==1) throw new IllegalStateException("worker interrupted before transport authorization");
            assertThat(allowed.getAsBoolean()).isTrue();
            if (attempt==2) return new WebPushSender.Result(WebPushSender.Outcome.RETRY,"HTTP_503","180");
            if (attempt==3) post.run();  // a newer message arrives before old acknowledgement
            return new WebPushSender.Result(WebPushSender.Outcome.ACCEPTED,null,null);
        });
        var worker = new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc,sender);
        post.run();
        post.run();
        org.assertj.core.api.Assertions.assertThatThrownBy(worker::poll).isInstanceOf(IllegalStateException.class);
        assertThat(calls.get()).isOne();
        Runnable expire = () -> jdbc.update("UPDATE interaction_push SET ready_at=now() WHERE subscription_id=?",member.subscription());
        worker.poll();
        assertThat(jdbc.queryForObject("""
                SELECT pending AND ready_at>now()+interval '2 minutes'
                FROM interaction_push WHERE subscription_id=?
                """,Boolean.class,member.subscription())).isTrue();
        expire.run();
        worker.poll();
        worker.poll();
        worker.poll();
        assertThat(calls.get()).isEqualTo(4);
        post.run();
        jdbc.update("UPDATE push_subscriptions SET revoked_at=now() WHERE id=?",member.subscription());
        worker.poll();
        assertThat(calls.get()).isEqualTo(4);
        jdbc.update("UPDATE push_subscriptions SET revoked_at=null WHERE id=?",member.subscription());
        post.run();
        jdbc.update("UPDATE friendships SET ended_at=now() WHERE id=?",friendship);
        worker.poll();
        assertThat(calls.get()).isEqualTo(4);
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void interactionDispatchSeparatesExpiryDeviceAcceptanceAndMissingSamples() {
        var sender = fixture(NOW.plusSeconds(90));
        var receiver = fixture(NOW.plusSeconds(90));
        var second = UUID.randomUUID();
        var endpoint = ENDPOINT + "/" + second;
        jdbc.update("""
                INSERT INTO push_subscriptions (id, account_id, endpoint, endpoint_digest, p256dh, auth,
                                                registered_session_id, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, now())
                """, second, receiver.account(), endpoint, ApiRequest.sha256(endpoint), RECEIVER_KEY,
                AUTH, UUID.randomUUID());
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES(?,?,?,now())",
                event, sender.account(), receiver.account());
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try {
            var metrics = new PushQueueMetrics(jdbc, clock, registry, 30000);
            var backlog = registry.get("shareroom.push.backlog").tag("queue","interaction").gauge();
            var expired = registry.get("shareroom.push.interaction.expired.pending").gauge();
            assertThat(backlog.value()).isNaN();
            assertThat(expired.value()).isNaN();
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '1 day'-interval '1 microsecond' WHERE event_id=?", event);
            metrics.refresh();
            assertThat(backlog.value()).isZero();
            metrics.refreshExpired();
            assertThat(expired.value()).isEqualTo(2);
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '1 day' WHERE event_id=?", event);
            metrics.refresh();
            assertThat(backlog.value()).isZero();
            metrics.refreshExpired();
            assertThat(expired.value()).isEqualTo(2);
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '1 day'+interval '1 microsecond' WHERE event_id=?", event);
            metrics.refreshExpired();
            assertThat(expired.value()).isZero();
            jdbc.update("""
                    INSERT INTO ai_jobs(id,owner_id,kind,input,status,created_at)
                    VALUES(gen_random_uuid(),?, 'PERSONAL_TEXT','{}','PENDING',now()-interval '5 minutes')
                    """, receiver.account());
            metrics.refresh();
            assertThat(backlog.value()).isEqualTo(2);
            assertThat(registry.get("shareroom.ai.backlog").gauge().value()).isOne();
            assertThat(registry.get("shareroom.ai.oldest.delay").gauge().value()).isEqualTo(300);
            var calls = new AtomicInteger();
            var dbTime = jdbc.queryForObject("SELECT now()", Timestamp.class).toInstant();
            var fake = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json,
                    Clock.fixed(dbTime.minusSeconds(2), ZoneOffset.UTC), request -> {
                calls.incrementAndGet();
                return new WebPushSender.Response(request.uri().toString().equals(endpoint) ? 410 : 201, null);
            });
            var worker = new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc, fake);
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '1 day' WHERE event_id=?", event);
            worker.poll();
            assertThat(calls.get()).isZero();
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '1 day'+interval '1 microsecond' WHERE event_id=?", event);
            worker.poll();
            worker.poll();
            assertThat(calls.get()).isEqualTo(2);
            assertThat(jdbc.queryForList("SELECT id FROM push_subscriptions WHERE account_id=? AND revoked_at IS NULL",
                    UUID.class, receiver.account())).containsExactly(receiver.subscription());
            metrics.refresh();
            assertThat(backlog.value()).isZero();
            assertThat(registry.get("shareroom.push.interaction.unconfirmed").gauge().value()).isZero();
            var noDevice = registry.get("shareroom.push.interaction.no.device").gauge();
            assertThat(noDevice.value()).isZero();
            jdbc.update("UPDATE push_subscriptions SET revoked_at=now() WHERE id=?", receiver.subscription());
            metrics.refresh();
            assertThat(noDevice.value()).isOne();
            jdbc.update("UPDATE push_subscriptions SET revoked_at=null,updated_at=clock_timestamp() WHERE id=?", receiver.subscription());
            metrics.refresh();
            assertThat(noDevice.value()).isZero();
            worker.poll();
            assertThat(calls.get()).isEqualTo(2);
            when(clock.instant()).thenReturn(NOW.plusSeconds(61));
            assertThat(backlog.value()).isNaN();
            assertThat(noDevice.value()).isNaN();
            assertThat(expired.value()).isZero();
            when(clock.instant()).thenReturn(NOW.plusSeconds(601));
            assertThat(expired.value()).isNaN();
        } finally { registry.close(); }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void explicitRetriesStopAfterFourAndExpiredLegacyClaimsStayUnconfirmed() {
        var author = fixture(NOW.plusSeconds(90));
        var targets = new UUID[3];
        for (int n=0; n<3; n++) {
            var receiver = fixture(NOW.plusSeconds(90));
            targets[n] = UUID.randomUUID();
            jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES(?,?,?,now())",
                    targets[n], author.account(), receiver.account());
            jdbc.update("UPDATE interaction_push SET attempts=? WHERE event_id=?", n+2, targets[n]);
        }
        var calls = new AtomicInteger();
        var fake = new WebPushSender(PUBLIC_KEY,PRIVATE_KEY,SUBJECT,json,Clock.systemUTC(), request -> {
            calls.incrementAndGet();
            return new WebPushSender.Response(503,"60");
        });
        var worker = new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc,fake);
        worker.poll();
        worker.poll();
        assertThat(calls.get()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT attempts=3 AND pending AND ready_at>now() FROM interaction_push WHERE event_id=?",
                Boolean.class,targets[0])).isTrue();
        assertThat(jdbc.queryForObject("SELECT attempts=4 AND NOT pending AND isfinite(ready_at) FROM interaction_push WHERE event_id=?",
                Boolean.class,targets[1])).isTrue();
        assertThat(jdbc.queryForObject("SELECT attempts=4 AND pending AND ready_at<=now() FROM interaction_push WHERE event_id=?",
                Boolean.class,targets[2])).isTrue();
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try {
            var metrics = new PushQueueMetrics(jdbc, clock, registry, 30000);
            metrics.refresh();
            assertThat(registry.get("shareroom.push.interaction.unconfirmed").gauge().value()).isOne();
            jdbc.update("UPDATE interaction_inbox SET happened_at=now()-interval '72 hours' WHERE event_id IN (?,?,?)",
                    targets[0],targets[1],targets[2]);
            metrics.refreshExpired();
            var expired = registry.get("shareroom.push.interaction.expired.pending").gauge();
            assertThat(expired.value()).isOne();
            worker.poll();
            assertThat(calls.get()).isEqualTo(2);
            jdbc.update("UPDATE interaction_inbox SET read_at=now() WHERE event_id=?",targets[0]);
            metrics.refreshExpired();
            assertThat(expired.value()).isZero();
        } finally { registry.close(); }
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void unconfirmedFourthInteractionIsNeverAutomaticallyReplayed() {
        var sender = fixture(NOW.plusSeconds(90));
        var receiver = fixture(NOW.plusSeconds(90));
        UUID event = UUID.randomUUID();
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES(?,?,?,now())",
                event, sender.account(), receiver.account());
        jdbc.update("UPDATE interaction_push SET attempts=3 WHERE event_id=?", event);
        var calls = new AtomicInteger();
        var fake = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, Clock.systemUTC(), request -> {
            calls.incrementAndGet();
            throw new IllegalStateException("simulated termination after provider acceptance");
        });
        var worker = new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc, fake);
        org.assertj.core.api.Assertions.assertThatThrownBy(worker::poll).isInstanceOf(IllegalStateException.class);
        new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc, fake).poll();
        assertThat(calls.get()).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT NOT pending AND ready_at='infinity' AND attempts=4 FROM interaction_push WHERE event_id=?
                """, Boolean.class, event)).isTrue();
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try {
            var metrics = new PushQueueMetrics(jdbc, clock, registry, 30000);
            metrics.refresh();
            assertThat(registry.get("shareroom.push.interaction.unconfirmed").gauge().value()).isOne();
            assertThat(registry.get("shareroom.push.backlog").tag("queue","interaction").gauge().value()).isZero();
        } finally { registry.close(); }
    }

    @ParameterizedTest(name = "interactionConnection-{index}")
    @ValueSource(ints = {0,1,4})
    @org.springframework.transaction.annotation.Transactional
    void interactionRetriesOnlyKnownConnectionFailuresWithinFourAttempts(int failures) {
        var author = fixture(NOW.plusSeconds(90));
        var recipient = fixture(NOW.plusSeconds(90));
        var event = UUID.randomUUID();
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES(?,?,?,now())",
                event, author.account(), recipient.account());
        var calls = new AtomicInteger();
        var fake = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, Clock.systemUTC(), request -> {
            int attempt = calls.incrementAndGet();
            if (failures == 0) throw new IOException("response lost");
            if (attempt <= failures) throw new ConnectException("refused");
            return new WebPushSender.Response(201, null);
        });
        var worker = new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc, fake);
        jdbc.update("UPDATE interaction_push SET ready_at=now()+interval '1 microsecond' WHERE event_id=?", event);
        worker.poll();
        assertThat(calls).hasValue(0);
        jdbc.update("UPDATE interaction_push SET ready_at=now() WHERE event_id=?", event);
        int expected = failures == 0 ? 1 : Math.min(failures+1, 4);
        for (int i=1; i<=expected; i++) {
            worker.poll();
            worker.poll();
            assertThat(calls).hasValue(i);
            if (i < expected) {
                assertThat(jdbc.queryForObject("""
                        SELECT attempts=? AND pending AND isfinite(ready_at) AND ready_at>now()
                        FROM interaction_push WHERE event_id=?
                        """,Boolean.class,i,event)).isTrue();
                jdbc.update("UPDATE interaction_push SET ready_at=now() WHERE event_id=?", event);
            }
        }
        new com.oneul.shareroom.push.application.InteractionPushWorker(jdbc, fake).poll();
        assertThat(calls).hasValue(expected);
        assertThat(jdbc.queryForObject("""
                SELECT attempts=? AND NOT pending AND isfinite(ready_at)=?
                FROM interaction_push WHERE event_id=?
                """,Boolean.class,expected,failures!=0,event)).isTrue();
    }

    private Fixture fixture(Instant startsAt) {
        UUID account = UUID.randomUUID();
        UUID subscription = UUID.randomUUID();
        String endpoint = ENDPOINT + "/" + subscription;
        jdbc.update("""
                INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name) VALUES (?, 'fixture', ?, '테스트')
                """, account, account.toString());
        jdbc.update("""
                INSERT INTO push_subscriptions (id, account_id, endpoint, endpoint_digest, p256dh, auth,
                                                registered_session_id, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, subscription, account, endpoint, ApiRequest.sha256(endpoint), RECEIVER_KEY,
                AUTH, UUID.randomUUID(), Timestamp.from(NOW.minusSeconds(1)));
        return meetingFor(account, subscription, startsAt, NOW);
    }

    @Test
    void upgradingOpenFriendRequestsDoesNotNotifyRetroactively() {
        String schema = "upgrade_friend_requests";
        org.flywaydb.core.Flyway.configure().dataSource(jdbc.getDataSource()).schemas(schema)
                .target("47").load().migrate();
        var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        ds.setSchema(schema);
        var upgrade = new JdbcTemplate(ds);
        UUID author = UUID.randomUUID(), recipient = UUID.randomUUID(), friendship = UUID.randomUUID();
        for (UUID account : java.util.List.of(author, recipient)) {
            upgrade.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,'test',?,'user')",
                    account, account.toString());
            var endpoint = ENDPOINT + "/" + UUID.randomUUID();
            upgrade.update("""
                    INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id,updated_at)
                    VALUES(gen_random_uuid(),?,?,?,?,?,gen_random_uuid(),now())
                    """, account, endpoint, ApiRequest.sha256(endpoint), RECEIVER_KEY, AUTH);
        }
        upgrade.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES (?,?,?,now()-interval '1 day')",
                friendship, author, recipient);
        org.flywaydb.core.Flyway.configure().dataSource(jdbc.getDataSource()).schemas(schema)
                .target("48").load().migrate();
        String request = "SELECT account_id FROM current_interactions WHERE kind='FRIEND_REQUEST'";
        String queued = "SELECT account_id FROM current_interactions i JOIN interaction_push p ON p.notice_id=i.id AND p.pending";
        assertThat(upgrade.queryForList(request,UUID.class)).containsExactly(recipient);
        assertThat(upgrade.queryForList(queued,UUID.class)).isEmpty();
        upgrade.update("UPDATE friendships SET ended_at=now()");
        upgrade.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES (gen_random_uuid(),?,?,now())",
                author, recipient);
        assertThat(upgrade.queryForList(queued,UUID.class)).containsExactly(recipient);
        upgrade.update("UPDATE friendships SET accepted_at=now() WHERE ended_at IS NULL");
        assertThat(upgrade.queryForList(queued,UUID.class)).containsExactly(author);
        upgrade.update("UPDATE friendships SET ended_at=now() WHERE ended_at IS NULL");
        assertThat(upgrade.queryForList("SELECT id FROM current_interactions",UUID.class)).isEmpty();
        assertThat(upgrade.queryForList("SELECT notice_id FROM interaction_push",UUID.class)).isEmpty();
    }

    private Fixture meetingFor(UUID account, UUID subscription, Instant startsAt, Instant dueAt) {
        UUID team = UUID.randomUUID();
        UUID meeting = UUID.randomUUID();
        UUID membership = UUID.randomUUID();
        UUID preference = UUID.randomUUID();
        UUID job = UUID.randomUUID();
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, '테스트 팀')", team);
        jdbc.update("""
                INSERT INTO meetings (id, team_id, title, status, starts_at) VALUES (?, ?, '비공개 회차', 'SCHEDULED', ?)
                """, meeting, team, Timestamp.from(startsAt));
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at) VALUES (?, ?, ?, 'MEMBER', ?)
                """, membership, team, account, Timestamp.from(NOW));
        jdbc.update("""
                INSERT INTO reminder_preferences (id, team_id, meeting_id, membership_id, account_id, enabled, updated_at)
                VALUES (?, ?, ?, ?, ?, TRUE, ?)
                """, preference, team, meeting, membership, account, Timestamp.from(NOW));
        jdbc.update("""
                INSERT INTO reminder_jobs (id, preference_id, meeting_id, account_id, schedule_revision, subscription_id,
                                           due_at) VALUES (?, ?, ?, ?, 1, ?, ?)
                """, job, preference, meeting, account, subscription, Timestamp.from(dueAt));
        return new Fixture(account, meeting, membership, preference, subscription, job);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="SHAREROOM_RECOVERY_DRILL",matches="1")
    void recoversKnownUnsentWorkFromAnIsolatedDump() throws Exception {
        var pending=fixture(NOW.plusSeconds(90));
        String user=POSTGRES.getUsername(), database=POSTGRES.getDatabaseName(), recovered="drill_push";
        for (String[] command : java.util.List.of(
                new String[]{"pg_dump","-U",user,"-Fc","-f","/tmp/push.dump",database},
                new String[]{"createdb","-U",user,recovered},
                new String[]{"pg_restore","-U",user,"--exit-on-error","-d",recovered,"/tmp/push.dump"})) {
            var result=POSTGRES.execInContainer(command);
            assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        }
        RESTART_REQUESTS.set(0);
        java.net.URI health;
        try (var server = new SpringApplicationBuilder(ShareroomApplication.class, RestartProvider.class)
                .run("--server.port=0","--google.client.id=false","--spring.datasource.url="
                                +POSTGRES.getJdbcUrl().replace("/"+database,"/"+recovered),
                        "--spring.datasource.username="+user,"--spring.datasource.password="+POSTGRES.getPassword(),
                        "--shareroom.push.worker.enabled=true","--SHAREROOM_VAPID_PUBLIC_KEY="+PUBLIC_KEY,
                        "--SHAREROOM_VAPID_PRIVATE_KEY="+PRIVATE_KEY,"--SHAREROOM_PUSH_SUBJECT="+SUBJECT)) {
            int port=((org.springframework.boot.web.server.context.WebServerApplicationContext)server).getWebServer().getPort();
            health=java.net.URI.create("http://127.0.0.1:"+port+"/actuator/health");
            var restored=server.getBean(JdbcTemplate.class);
            Instant deadline=Instant.now().plusSeconds(10);
            while (Instant.now().isBefore(deadline) && !"ACCEPTED".equals(restored.queryForObject(
                    "SELECT status FROM reminder_jobs WHERE id=?",String.class,pending.job()))) Thread.sleep(30);
            assertThat(restored.queryForObject("SELECT status FROM reminder_jobs WHERE id=?",String.class,pending.job())).isEqualTo("ACCEPTED");
            assertThat(RESTART_REQUESTS.get()).isOne();
            assertThat(job(pending).status()).isEqualTo("PENDING");
            com.oneul.shareroom.RecoveryDrill.mark("push restored known-unsent job accepted once by test transport");
        }
        try(var client=java.net.http.HttpClient.newHttpClient()) {
            var probe=java.net.http.HttpRequest.newBuilder(health).timeout(java.time.Duration.ofSeconds(3)).build();
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                    ()->client.send(probe,java.net.http.HttpResponse.BodyHandlers.discarding()));
            com.oneul.shareroom.RecoveryDrill.mark("app closed and loopback health connection unavailable");
        }
    }

    private JobState job(Fixture fixture) {
        return jdbc.queryForObject("""
                SELECT status, attempt_count, retry_after, provider_accepted_at, last_error_code
                FROM reminder_jobs WHERE id = ?
                """, (row, index) -> new JobState(row.getString("status"), row.getInt("attempt_count"),
                instant(row.getTimestamp("retry_after")), instant(row.getTimestamp("provider_accepted_at")),
                row.getString("last_error_code")), fixture.job());
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private record Fixture(UUID account, UUID meeting, UUID membership, UUID preference, UUID subscription, UUID job) {
    }

    private record JobState(String status, int attempts, Instant retryAt, Instant acceptedAt, String error) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RestartProvider {
        @Bean @Primary Clock restartedClock() {
            return Clock.fixed(NOW.plusSeconds(30), ZoneOffset.UTC);
        }

        @Bean @Primary WebPushSender.Transport provider() {
            return request -> {
                RESTART_REQUESTS.incrementAndGet();
                return new WebPushSender.Response(201, null);
            };
        }
    }
}
