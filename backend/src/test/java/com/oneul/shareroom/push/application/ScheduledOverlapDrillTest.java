package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.oneul.shareroom.ai.application.AiJobs;
import com.oneul.shareroom.ai.application.AiMeter;
import com.oneul.shareroom.ai.application.DraftGenerator;
import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.infrastructure.PersonalPushJobs;
import com.oneul.shareroom.push.infrastructure.PushMessage;
import com.oneul.shareroom.push.infrastructure.WebPushSender;
import com.oneul.shareroom.team.application.TeamService;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.push.infrastructure.WebPushSender.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** Replay the registered Spring callbacks on one scheduler at a chosen common due time. */
@Testcontainers
@DirtiesContext
@EnabledIfEnvironmentVariable(named="SHAREROOM_SCHEDULER_DRILL",matches="1")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","google.client.id=false","spring.session.jdbc.cleanup-cron=-",
        "shareroom.push.worker.enabled=true","shareroom.notices.scheduler.enabled=false",
        "shareroom.ai.worker.enabled=true","shareroom.ai.base-url=http://127.0.0.1:1",
        "shareroom.ai.api-key=","shareroom.ai.api-key-file=","spring.datasource.hikari.maximum-pool-size=4",
        "SHAREROOM_AI_DAILY_CALL_LIMIT=100"})
@Import(ScheduledOverlapDrillTest.Scheduling.class)
class ScheduledOverlapDrillTest {
    @Container @ServiceConnection static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12");
    @Autowired ControlledScheduler timer;
    @Autowired PersonalPushWorker personal;
    @Autowired PersonalPushJobs jobs;
    @Autowired TeamService teams;
    @Autowired AiJobs ai;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired @Qualifier("apiTraffic") Filter traffic;
    @MockitoBean WebPushSender sender;
    @MockitoBean DraftGenerator generator;
    @MockitoBean Clock clock;
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2028-01-01T00:00:00Z"));

    @TestConfiguration
    static class Scheduling {
        @Bean ControlledScheduler taskScheduler() { return new ControlledScheduler(); }
    }

    static class ControlledScheduler extends ThreadPoolTaskScheduler {
        final Map<String,Runnable> callbacks = new ConcurrentHashMap<>();
        final Map<String,Duration> intervals = new ConcurrentHashMap<>();

        ControlledScheduler() {
            setPoolSize(1);
            setThreadNamePrefix("one-scheduler-");
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task,Duration period) {
            return scheduleWithFixedDelay(task,Instant.now(),period);
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task,Instant start,Duration period) {
            // Spring wraps the callback to track its last execution. Its description is Class.method.
            String name = task.toString();
            String id = name.substring(name.lastIndexOf('.',name.lastIndexOf('.')-1)+1);
            callbacks.put(id,task);
            intervals.put(id,period);
            // Do not allow a wall-clock tick to race the deliberately aligned replay.
            return super.scheduleWithFixedDelay(task,start.plusSeconds(3600),period);
        }

        ScheduledFuture<?> tick(String id,long origin,AtomicLong elapsed) {
            assertThat(callbacks).containsKey(id);
            return schedule(() -> {
                elapsed.set(System.nanoTime()-origin);
                callbacks.get(id).run();
            },Instant.now());
        }

        ScheduledFuture<?> repeat(String id, Instant secondDue, Span span, CountDownLatch first, CountDownLatch second) {
            Duration delay = intervals.get(id);
            return super.scheduleWithFixedDelay(() -> {
                long begin = System.nanoTime();
                callbacks.get(id).run();
                if (span.first==0) {
                    span.first = begin;
                    first.countDown();
                } else if (span.second==0) {
                    span.second = begin;
                    second.countDown();
                }
            },secondDue.minus(delay),delay);
        }
    }

    static class Span {
        long first;
        long second;
        double millis() { return (second-first)/1e6; }
    }

    @Test
    void compareSharedSchedulerAndDispatcherOnTheSameJobs() throws Exception {
        assertThat(PG.getHost()).isIn("localhost","127.0.0.1");
        assertThat(timer.intervals).containsEntry("PushDispatcher.personal",Duration.ofSeconds(5))
                .containsEntry("DeliverySchedule.tick",Duration.ofSeconds(1))
                .containsEntry("PushDispatcher.interactions",Duration.ofSeconds(2))
                .containsEntry("RoutineReminderWorker.prepareToday",Duration.ofSeconds(30))
                .containsEntry("ApiTraffic.persist",Duration.ofSeconds(10))
                .containsEntry("AiWorker.poll",Duration.ofMillis(1500));
        when(clock.instant()).thenAnswer(call -> now.get());
        when(generator.generate(any(),any(),any(),any())).thenAnswer(call -> {
            AiMeter meter = call.getArgument(3);
            meter.begin("GENERATION","in-memory").accept(true,new AiMeter.Usage(1L,1L,null));
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource","TASK").put("title","루틴 검토");
            return result;
        });
        for (int i=1;i<=3;i++) {
            run(i,false);
            run(i,true);
        }
        periodic(false);
        periodic(true);
    }

    private void periodic(boolean isolated) throws Exception {
        // Start each real recurring task one period before the same nominal second occurrence.
        // This deliberately uses wall time, independent of the fixed business clock.
        var first = new CountDownLatch(3);
        var second = new CountDownLatch(3);
        var routine = new Span();
        var stats = new Span();
        var aiTick = new Span();
        var target = Instant.now().plusMillis(30_500);
        var timers = List.of(timer.repeat("RoutineReminderWorker.prepareToday",target,routine,first,second),
                timer.repeat("ApiTraffic.persist",target,stats,first,second),
                timer.repeat("AiWorker.poll",target,aiTick,first,second));
        try {
            assertThat(first.await(35,TimeUnit.SECONDS)).isTrue();
            UUID owner = UUID.randomUUID();
            seed(owner,UUID.randomUUID());
            int before = db.queryForObject("SELECT sum(requests) FROM api_traffic_totals",Integer.class);
            traffic.doFilter(new MockHttpServletRequest("GET","/api/me"),new MockHttpServletResponse(),new MockFilterChain());
            var job = ai.start(owner,UUID.randomUUID(),new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,
                    json.createObjectNode().put("externalConsent",true).put("text","루틴 검토")));
            var calls = new AtomicInteger();
            var began = new AtomicLong();
            var ended = new AtomicLong();
            doAnswer(invocation -> {
                assertThat(invocation.getArgument(3, PushMessage.class)).isEqualTo(PushMessage.PERSONAL_EVENT);
                BooleanSupplier authorized = invocation.getArgument(4);
                if (!authorized.getAsBoolean()) return new WebPushSender.Result(CLAIM_LOST,null,null);
                int current = calls.incrementAndGet();
                if (current==1) began.set(System.nanoTime());
                Thread.sleep(120);
                if (current==20) ended.set(System.nanoTime());
                return new WebPushSender.Result(ACCEPTED,null,null);
            }).when(sender).sendPersonal(any(),any(),any(),any(),any());
            var trigger = isolated ? timer.tick("PushDispatcher.personal",System.nanoTime(),new AtomicLong())
                    : timer.schedule(personal::poll,Instant.now());
            assertThat(second.await(15,TimeUnit.SECONDS)).isTrue();
            trigger.get(5,TimeUnit.SECONDS);
            await(() -> count(owner,"ACCEPTED")==20);
            await(() -> "REVIEW".equals(ai.get(owner,job.id()).status()));
            assertThat(db.queryForObject("SELECT count(*) FROM routine_days WHERE owner_id=?",Integer.class,owner)).isOne();
            assertThat(db.queryForObject("SELECT sum(requests) FROM api_traffic_totals",Integer.class)).isEqualTo(before+1);
            assertThat(calls.get()).isEqualTo(20);
            for (var span : List.of(routine,stats,aiTick)) {
                assertThat(span.second).isGreaterThan(began.get());
                assertThat(span.second < ended.get()).isEqualTo(isolated);
            }
            System.out.printf(Locale.ROOT,"PERIODIC isolated=%s routine_interval_ms=%.3f stats_interval_ms=%.3f "
                    + "ai_interval_ms=%.3f accepted=20%n",isolated,routine.millis(),stats.millis(),aiTick.millis());
        } finally {
            timers.forEach(task -> task.cancel(false));
        }
    }

    private void run(int round,boolean isolated) throws Exception {
        UUID owner = UUID.randomUUID(), team = UUID.randomUUID();
        seed(owner,team);
        int before = db.queryForObject("SELECT coalesce(sum(requests),0) FROM api_traffic_totals",Integer.class);
        traffic.doFilter(new MockHttpServletRequest("GET","/api/me"),new MockHttpServletResponse(),new MockFilterChain());
        var job = ai.start(owner,UUID.randomUUID(),new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,
                json.createObjectNode().put("externalConsent",true).put("text","루틴 검토")));
        assertThat(jobs.due()).hasSize(20);
        var sending = new CountDownLatch(1);
        var calls = new AtomicInteger();
        doAnswer(invocation -> {
            assertThat(invocation.getArgument(3, PushMessage.class)).isEqualTo(PushMessage.PERSONAL_EVENT);
            BooleanSupplier authorized = invocation.getArgument(4);
            if (!authorized.getAsBoolean()) return new WebPushSender.Result(CLAIM_LOST,null,null);
            int current = calls.incrementAndGet();
            sending.countDown();
            if (current<=20) Thread.sleep(120);
            return switch(current) {
                case 18 -> new WebPushSender.Result(RETRY,"PUSH_HTTP_503",null);
                case 19 -> new WebPushSender.Result(RETRY,"NETWORK_ERROR",null);
                case 20 -> new WebPushSender.Result(EXPIRED,"EXPIRED",null);
                default -> new WebPushSender.Result(ACCEPTED,null,null);
            };
        }).when(sender).sendPersonal(any(),any(),any(),any(),any());
        var start = new AtomicLong();
        var trigger = isolated ? timer.tick("PushDispatcher.personal",System.nanoTime(),start)
                : timer.schedule(personal::poll,Instant.now());
        assertThat(sending.await(5,TimeUnit.SECONDS)).isTrue();
        long due = System.nanoTime();
        var routine = new AtomicLong();
        var stats = new AtomicLong();
        var aiTick = new AtomicLong();
        var timers = List.of(timer.tick("RoutineReminderWorker.prepareToday",due,routine),
                timer.tick("ApiTraffic.persist",due,stats),timer.tick("AiWorker.poll",due,aiTick));
        var writes = new ArrayList<Long>();
        for (int i=0;i<100;i++) {
            long begin = System.nanoTime();
            var changed = teams.changeName(team,owner,"저장 "+i);
            writes.add(System.nanoTime()-begin);
            assertThat(changed.name()).isEqualTo("저장 "+i);
        }
        for (var callback : timers) callback.get(15,TimeUnit.SECONDS);
        trigger.get(15,TimeUnit.SECONDS);
        await(() -> count(owner,"ACCEPTED")==17 && count(owner,"EXPIRED")==1
                && count(owner,"UNKNOWN")==1 && count(owner,"RETRY")==1);
        await(() -> "REVIEW".equals(ai.get(owner,job.id()).status()));
        assertThat(db.queryForObject("SELECT count(*) FROM routine_days WHERE owner_id=?",Integer.class,owner)).isOne();
        assertThat(db.queryForObject("SELECT sum(requests) FROM api_traffic_totals",Integer.class)).isEqualTo(before+1);
        assertThat(calls.get()).isEqualTo(20);
        now.updateAndGet(time -> time.plusSeconds(61));
        assertThat(jobs.due()).hasSize(1);
        if (isolated) timer.tick("PushDispatcher.personal",System.nanoTime(),start).get(5,TimeUnit.SECONDS);
        else timer.schedule(personal::poll,Instant.now()).get(5,TimeUnit.SECONDS);
        await(() -> count(owner,"ACCEPTED")==18);
        assertThat(jobs.due()).isEmpty();
        assertThat(calls.get()).isEqualTo(21);
        assertThat(count(owner,"EXPIRED")).isOne();
        assertThat(count(owner,"UNKNOWN")).isOne();
        writes.sort(Long::compare);
        System.out.printf(Locale.ROOT,"SCHEDULER isolated=%s run=%d routine_ms=%.3f stats_ms=%.3f ai_ms=%.3f "
                + "writes=100 save_p95_ms=%.3f due=20,1,0 accepted=18 unknown=1 expired=1%n",
                isolated,round,routine.get()/1e6,stats.get()/1e6,aiTick.get()/1e6,writes.get(94)/1e6);
    }

    private int count(UUID owner,String outcome) {
        return db.queryForObject("""
                SELECT count(*) FROM personal_reminder_deliveries d JOIN push_subscriptions s ON s.id=d.subscription_id
                WHERE s.account_id=? AND d.outcome=?
                """,Integer.class,owner,outcome);
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean() && System.nanoTime()<limit) Thread.sleep(30);
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private void seed(UUID owner,UUID team) {
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                owner,owner.toString());
        db.update("INSERT INTO teams(id,name) VALUES(?,'시험')",team);
        db.update("""
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                VALUES(gen_random_uuid(),?,?,'LEADER',now())
                """,team,owner);
        String endpoint = "https://example.invalid/"+owner;
        db.update("""
                INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id)
                VALUES(gen_random_uuid(),?,?,?,'synthetic','synthetic',gen_random_uuid())
                """,owner,endpoint,ApiRequest.sha256(endpoint));
        var start = java.sql.Timestamp.from(now.get().plusSeconds(120));
        db.update("""
                WITH items AS (
                    INSERT INTO personal_events(id,owner_id,title,starts_at)
                    SELECT gen_random_uuid(),?,'일정',? FROM generate_series(1,20)
                    RETURNING id,owner_id)
                INSERT INTO personal_reminders(owner_id,target_type,target_id,enabled,lead)
                SELECT owner_id,'PERSONAL_EVENT',id,true,interval '2 minutes' FROM items
                """,owner,start);
        db.update("""
                WITH defaults AS (
                    INSERT INTO routine_templates(id,owner_id,title,items)
                    VALUES(gen_random_uuid(),?,'루틴',jsonb_build_array(jsonb_build_object(
                        'id',gen_random_uuid(),'title','검토','repeat','DAILY','startsLocalTime','23:59',
                        'quantity','1','remindAtStart',true))) RETURNING owner_id,id)
                INSERT INTO routine_defaults(owner_id,template_id) SELECT owner_id,id FROM defaults
                """,owner);
    }
}
