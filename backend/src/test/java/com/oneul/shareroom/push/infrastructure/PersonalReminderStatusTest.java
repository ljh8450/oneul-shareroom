package com.oneul.shareroom.push.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import com.oneul.shareroom.ShareroomApplication;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.push.application.DeliverySchedule;
import com.oneul.shareroom.push.application.PersonalPushWorker;
import com.oneul.shareroom.push.application.PersonalReminders;
import com.oneul.shareroom.push.application.PushSubscriptions;
import com.oneul.shareroom.push.domain.SubscriptionInput;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.push.application.PersonalReminders.Kind.TASK;
import static com.oneul.shareroom.push.infrastructure.WebPushSenderTest.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext
@Transactional
@SpringBootTest(classes = ShareroomApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false", "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false"})
class PersonalReminderStatusTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    private static final Instant DUE = Instant.parse("2030-01-01T10:00:00Z");
    private static final Instant END = DUE.plusSeconds(3600);
    private final UUID owner = UUID.randomUUID();
    private final UUID task = UUID.randomUUID();
    private UUID reminder;
    private final ArrayList<String> sent = new ArrayList<>();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PersonalReminders reminders;
    @Autowired private PersonalPushJobs jobs;
    @Autowired private PushSubscriptions subscriptions;
    @MockitoBean private Clock clock;

    @BeforeEach
    void schedule() {
        when(clock.instant()).thenReturn(DUE.minusSeconds(60));
        account(owner);
        jdbc.update("INSERT INTO personal_tasks(id,owner_id,title,due_at) VALUES(?,?,'fixture',?)",
                task, owner, Timestamp.from(DUE));
        reminder = reminders.set(owner, TASK, task, true, DUE).id();
    }

    private void account(UUID id) {
        jdbc.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'test')",
                id, id.toString());
        jdbc.update("""
                INSERT INTO spring_session(primary_id,session_id,creation_time,last_access_time,
                                           max_inactive_interval,expiry_time,principal_name)
                VALUES(?,?,?,?,3600,?,?)
                """, UUID.randomUUID().toString(), id.toString(), DUE.toEpochMilli(), DUE.toEpochMilli(),
                END.toEpochMilli(), id.toString());
    }

    private PushSubscriptions.Registration registration(UUID id, String device) {
        String address = "https://fcm.googleapis.com/fcm/send/" + device;
        return subscriptions.register(id, id.toString(), new SubscriptionInput(address, RECEIVER_KEY, AUTH));
    }

    private UUID register(UUID id, String device) {
        var stored = registration(id, device);
        assertThat(stored.created()).isTrue();
        return stored.id();
    }

    @Test
    void sharedPollUsesTheRightClockAndSeesWorkAfterAnIdleProbe() {
        register(owner, "poll");
        when(clock.instant()).thenReturn(DUE.minusNanos(1_000));
        var idle = DeliverySchedule.readDue(jdbc, clock);
        assertThat(idle.personal()).isFalse();
        assertThat(idle.interaction()).isFalse();
        assertThat(idle.ai()).isFalse();
        jdbc.update("""
                INSERT INTO interaction_inbox(account_id,kind,scope_id,event_id)
                VALUES (?,'FRIEND',gen_random_uuid(),gen_random_uuid())
                """, owner);
        jdbc.update("""
                INSERT INTO ai_jobs(id,owner_id,kind,input,status)
                VALUES (gen_random_uuid(),?,'PERSONAL_PLAN','{}','PENDING')
                """, owner);
        when(clock.instant()).thenReturn(DUE);
        var ready = DeliverySchedule.readDue(jdbc, clock);
        assertThat(ready.personal()).isTrue();
        assertThat(ready.interaction()).isTrue();
        assertThat(ready.ai()).isTrue();
        jdbc.update("UPDATE interaction_push SET ready_at=now()+interval '1 second'");
        jdbc.update("UPDATE ai_jobs SET status='RUNNING', leased_at=now()-interval '4 minutes'");
        when(clock.instant()).thenReturn(END);
        var retry = DeliverySchedule.readDue(jdbc, clock);
        assertThat(retry.personal()).isFalse();
        assertThat(retry.interaction()).isFalse();
        assertThat(retry.ai()).isTrue();
        jdbc.update("UPDATE interaction_push SET ready_at=now(),attempts=4");
        jdbc.update("UPDATE ai_jobs SET created_at=now()-interval '30 days'");
        var exhausted = DeliverySchedule.readDue(jdbc, clock);
        assertThat(exhausted.interaction()).isFalse();
        assertThat(exhausted.ai()).isFalse();
    }

    private void poll() {
        var sender = new WebPushSender(PUBLIC_KEY, PRIVATE_KEY, SUBJECT, json, clock, request -> {
            String device = request.uri().getPath().substring("/fcm/send/".length());
            sent.add(device);
            int code = switch (device) {
                case "gone" -> 410;
                case "missing" -> 404;
                case "new" -> 201;
                default -> throw new AssertionError("unexpected device");
            };
            return new WebPushSender.Response(code, null);
        });
        new PersonalPushWorker(jobs, sender).poll();
    }

    private void status(String expected) {
        var item = reminders.target(owner, TASK, task).reminder();
        assertThat(item.status()).isEqualTo(expected);
        assertThat(reminders.list(owner)).containsExactly(item);
        if (item.enabled()) assertThat(reminders.open(owner, reminder).reminder()).isEqualTo(item);
        else assertThatThrownBy(() -> reminders.open(owner, reminder)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void allDevicesGoneNeedsRegistrationAndOnlyANewAddressCanReceiveThisScheduleOnce() {
        var other = UUID.randomUUID();
        account(other);
        register(other, "unrelated");
        assertThatThrownBy(() -> reminders.open(other, reminder)).isInstanceOf(ApiFailure.class);
        var expired = register(owner, "gone");
        register(owner, "missing");
        when(clock.instant()).thenReturn(DUE);
        status("PENDING");
        poll();
        poll();
        status("REGISTRATION_REQUIRED");
        assertThat(sent).containsExactlyInAnyOrder("missing", "gone");
        assertThat(jobs.due()).isEmpty();
        assertThat(registration(owner, "gone")).isEqualTo(new PushSubscriptions.Registration(expired, false));
        subscriptions.requireActive(owner, expired);
        status("PENDING");
        poll();
        assertThat(sent).hasSize(2);
        var replacement = register(owner, "new");
        assertThat(jobs.due()).extracting(PersonalPushJobs.Job::subscription).containsExactly(replacement);
        poll();
        poll();
        assertThat(sent).containsExactlyInAnyOrder("missing", "gone", "new");
        status("DELIVERED");
    }

    @Test
    void voluntaryRevocationCanReactivateTheSameDeviceBeforeItsFirstAttempt() {
        var id = register(owner, "new");
        subscriptions.revoke(owner, id);
        when(clock.instant()).thenReturn(DUE);
        poll();
        assertThat(sent).isEmpty();
        status("PENDING");
        assertThat(registration(owner, "new")).isEqualTo(new PushSubscriptions.Registration(id, false));
        subscriptions.requireActive(owner, id);
        poll();
        poll();
        assertThat(sent).containsExactly("new");
        status("DELIVERED");
    }

    @Test
    void lateGoneForAnOlderClaimDoesNotRevokeOrResendToTheRefreshedSubscription() {
        UUID subscription = register(owner, "gone");
        when(clock.instant()).thenReturn(DUE);
        var due = jobs.due();
        assertThat(due).hasSize(1);
        var job = due.getFirst();
        var claim = jobs.claim(job);
        assertThat(jobs.authorize(job, claim)).isTrue();
        assertThat(registration(owner, "gone")).isEqualTo(new PushSubscriptions.Registration(subscription, false));
        // CURRENT_TIMESTAMP is constant in this transaction. The registration must advance the DB version.
        var version = jdbc.queryForObject("SELECT updated_at FROM push_subscriptions WHERE id=?",
                Timestamp.class, subscription);
        assertThat(version.toInstant()).isAfter(claim.deviceVersion().toInstant());
        jobs.finish(job, claim, new WebPushSender.Result(WebPushSender.Outcome.GONE, "HTTP_410", null));
        assertThat(jdbc.queryForObject("""
                SELECT outcome FROM personal_reminder_deliveries
                WHERE reminder_id=? AND subscription_id=? AND due_at=?
                """, String.class, reminder, subscription, Timestamp.from(DUE))).isEqualTo("GONE");
        subscriptions.requireActive(owner, subscription);
        status("PENDING");
        assertThat(jobs.due()).isEmpty();
        poll();
        assertThat(sent).isEmpty();
    }

    @Test
    void upcomingListKeepsItsOrderAndLimitWithoutHidingAnOlderDetail() {
        register(owner, "gone");
        when(clock.instant()).thenReturn(DUE);
        poll();
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,due_at)
                SELECT gen_random_uuid(),?,'upcoming',?::timestamptz+i*interval '1 second'
                FROM generate_series(1,101) i
                """, owner, Timestamp.from(DUE));
        jdbc.update("""
                INSERT INTO personal_reminders(owner_id,target_type,target_id,enabled,lead)
                SELECT owner_id,'TASK',id,true,interval '0' FROM personal_tasks WHERE owner_id=? AND id<>?
                """, owner, task);
        when(clock.instant()).thenReturn(DUE.plusSeconds(1));
        var page = reminders.list(owner);
        assertThat(page).hasSize(100);
        for (int i = 0; i < page.size(); i++) {
            assertThat(page.get(i).remindAt()).isEqualTo(DUE.plusSeconds(i + 1));
            assertThat(page.get(i).status()).isEqualTo("PENDING");
        }
        assertThat(reminders.open(owner, reminder).reminder().status()).isEqualTo("REGISTRATION_REQUIRED");
    }

    @Test
    void acceptanceOnAnotherDeviceSurvivesRevocationAndExpiry() {
        register(owner, "gone");
        var accepted = register(owner, "new");
        when(clock.instant()).thenReturn(DUE);
        poll();
        subscriptions.revoke(owner, accepted);
        status("DELIVERED");
        when(clock.instant()).thenReturn(END);
        status("DELIVERED");
        assertThat(sent).containsExactlyInAnyOrder("gone", "new");
    }

    @Test
    void acceptanceForAnEarlierScheduleCannotHideLaterExpiration() {
        var accepted = register(owner, "new");
        when(clock.instant()).thenReturn(DUE);
        poll();
        status("DELIVERED");
        subscriptions.revoke(owner, accepted);
        register(owner, "gone");
        var later = DUE.plusSeconds(60);
        reminders.set(owner, TASK, task, true, later);
        when(clock.instant()).thenReturn(later);
        status("PENDING");
        poll();
        status("REGISTRATION_REQUIRED");
        assertThat(sent).containsExactly("new", "gone");
    }

    @Test
    void registrationGuidanceAndDispatchShareTheSameHalfOpenWindow() {
        register(owner, "gone");
        when(clock.instant()).thenReturn(DUE);
        assertThat(jobs.due()).hasSize(1);
        poll();
        status("REGISTRATION_REQUIRED");
        when(clock.instant()).thenReturn(DUE.minusNanos(1000));
        status("PENDING");
        when(clock.instant()).thenReturn(END.minusNanos(1000));
        status("REGISTRATION_REQUIRED");
        when(clock.instant()).thenReturn(END);
        status("EXPIRED");
        register(owner, "new");
        when(clock.instant()).thenReturn(END.minusNanos(1000));
        status("PENDING");
        assertThat(jobs.due()).hasSize(1);
        when(clock.instant()).thenReturn(END);
        status("EXPIRED");
        assertThat(jobs.due()).isEmpty();
        poll();
        assertThat(sent).containsExactly("gone");
    }

    @Test
    void noEvidenceOrADifferentDueTimeCannotTriggerGuidance() {
        when(clock.instant()).thenReturn(DUE);
        status("PENDING");
        register(owner, "gone");
        poll();
        status("REGISTRATION_REQUIRED");
        var later = DUE.plusSeconds(60);
        assertThat(reminders.set(owner, TASK, task, true, later).id()).isEqualTo(reminder);
        when(clock.instant()).thenReturn(later);
        status("PENDING");
        assertThat(jobs.due()).isEmpty();
    }

    @Test
    void cancellationAndCompletionStopDeliveryEvenAfterRegistration() {
        register(owner, "gone");
        when(clock.instant()).thenReturn(DUE);
        poll();
        status("REGISTRATION_REQUIRED");
        reminders.set(owner, TASK, task, false, null);
        status("DISABLED");
        register(owner, "new");
        poll();
        reminders.set(owner, TASK, task, true, DUE.plusSeconds(60));
        jdbc.update("UPDATE personal_tasks SET completed_at=? WHERE id=?", Timestamp.from(DUE), task);
        when(clock.instant()).thenReturn(DUE.plusSeconds(60));
        poll();
        assertThat(sent).containsExactly("gone");
        assertThat(reminders.list(owner)).isEmpty();
        assertThatThrownBy(() -> reminders.open(owner, reminder)).isInstanceOf(ApiFailure.class);
    }

    @ParameterizedTest(name = "mixedOutcome-{index}")
    @ValueSource(strings = {"UNKNOWN", "PREPARING", "RETRY", "REJECTED", "EXPIRED"})
    void mixedResultsAreNeverEvidenceThatAllAddressesExpired(String otherOutcome) {
        register(owner, "gone");
        when(clock.instant()).thenReturn(DUE);
        poll();
        UUID other = register(owner, "new");
        jdbc.update("""
                INSERT INTO personal_reminder_deliveries(reminder_id,subscription_id,due_at,outcome)
                VALUES(?,?,?,?)
                """, reminder, other, Timestamp.from(DUE), otherOutcome);
        subscriptions.revoke(owner, other);
        status("PENDING");
        poll();
        assertThat(sent).containsExactly("gone");
    }
}
