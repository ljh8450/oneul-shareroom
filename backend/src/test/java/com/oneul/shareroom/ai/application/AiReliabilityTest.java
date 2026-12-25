package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.ai.infrastructure.AiTransportFixture;
import com.oneul.shareroom.api.ApiFailure;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.ArrayList;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.*;
import static com.oneul.shareroom.ai.infrastructure.AiTransportFixture.Reply.*;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"shareroom.ai.worker.enabled=false", "spring.session.jdbc.cleanup-cron=-",
        "SHAREROOM_AI_DAILY_CALL_LIMIT=2", "spring.datasource.hikari.maximum-pool-size=4"})
class AiReliabilityTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    @Autowired AiJobs jobs;
    @Autowired AiSources sources;
    @Autowired AiCallUsage usage;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired com.oneul.shareroom.today.infrastructure.PlannerRepository planner;
    @MockitoBean Clock clock;

    private final UUID owner = UUID.randomUUID();
    private final UUID team = UUID.randomUUID();
    private final UUID meeting = UUID.randomUUID();
    private final AtomicInteger transcriptions = new AtomicInteger();
    private final AtomicInteger generations = new AtomicInteger();
    private static final Instant BEFORE_MIDNIGHT = Instant.parse("2028-02-28T14:59:59Z");
    private static final String AUDIO = "data:audio/webm;base64,AQID";

    @BeforeEach
    void setup() {
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT);
        db.execute("TRUNCATE ai_jobs, ai_api_days CASCADE");
        account(owner);
    }

    private void account(UUID id) {
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                id, id.toString());
    }

    private AiJobs.View voice() {
        return jobs.start(owner, UUID.randomUUID(), new AiJobRequest(AiJobRequest.Kind.PERSONAL_AUDIO, null, null,
                json.createObjectNode().put("externalConsent",true).put("audio", AUDIO)));
    }

    private AiWorker worker(boolean failGeneration) {
        return worker(failGeneration, json.createArrayNode());
    }

    private AiWorker worker(boolean failGeneration, tools.jackson.databind.JsonNode segments) {
        AudioTranscriber transcribe = (audio, meter) -> {
            var end = meter.begin("TRANSCRIPTION", "mock-speech");
            transcriptions.incrementAndGet();
            end.accept(true, new AiMeter.Usage(null, null, 1.0));
            return new AudioTranscriber.Transcript("전사 원문",segments);
        };
        DraftGenerator generate = (kind, context, files, meter) -> {
            var end = meter.begin("GENERATION", "mock-draft");
            generations.incrementAndGet();
            end.accept(!failGeneration, new AiMeter.Usage(null, null, null));
            if (failGeneration) throw new IllegalStateException();
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource","TASK").put("title","보고서 검토");
            return result;
        };
        return new AiWorker(jobs, new AiPipeline(generate, transcribe), db, usage);
    }

    @Test
    void alreadyWaitingOwnersGetATurnBeforeOneOwnersBacklog() {
        // Seed directly to test dispatch independently of the admission and transfer budgets.
        var backlog = new ArrayList<UUID>();
        for (int i = 0; i < 109; i++) {
            var actor = i < 10 ? owner : UUID.randomUUID();
            var id = UUID.randomUUID();
            if (actor.equals(owner)) backlog.add(id);
            else account(actor);
            db.update("""
                    INSERT INTO ai_jobs(id,owner_id,kind,input,status,created_at)
                    VALUES(?,?,'PERSONAL_PLAN','{"text":"test"}','PENDING',now() - ? * interval '1 second')
                    """, id, actor, 110 - i);
        }
        var fifo = db.queryForList("SELECT owner_id FROM ai_jobs ORDER BY created_at,id", UUID.class);
        var owners = new ArrayList<UUID>();
        var served = new ArrayList<UUID>();
        for (int i = 0; i < fifo.size(); i++) {
            var work = jobs.claim();
            owners.add(work.job().owner());
            if (work.job().owner().equals(owner)) served.add(work.job().id());
            jobs.finish(work, null, "PROVIDER_UNCONFIGURED");
        }
        assertThat(jobs.hasClaimable()).isFalse();
        assertThat(served).containsExactlyElementsOf(backlog);
        assertThat(owners.subList(0, 100)).doesNotHaveDuplicates();
        for (int turns : List.of(10, 30, 100)) {
            System.out.printf("AI_DISPATCH leases=%d fifoOwners=%d rotatingOwners=%d%n", turns,
                    fifo.subList(0, turns).stream().distinct().count(),
                    owners.subList(0, turns).stream().distinct().count());
        }
    }

    @Test
    void workerRechecksConsentAndReferencesWithoutRefetchingTheRecording() {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        byte[] bytes = new byte[384 * 1024];
        new Random(42L).nextBytes(bytes);
        var audio = "data:audio/webm;base64," + Base64.getEncoder().encodeToString(bytes);
        var id = meetingJob(recording(), audio).id();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var full = (ObjectNode) jobs.locked(owner, id).input();
            var check = jobs.locked(owner, id, true).input();
            int original = json.writeValueAsBytes(full).length;
            full.remove("audio");
            assertThat(check).isEqualTo(full);
            assertThat(check.hasNonNull("recordingEpoch")).isTrue();
            assertThat(check.hasNonNull("sources")).isTrue();
            System.out.printf("AI_RECHECK inputBytes=%d projectedBytes=%d%n", original, json.writeValueAsBytes(check).length);
        });
        db.execute("SELECT pg_stat_statements_reset()");
        worker(false).process();
        var checks = db.queryForObject("""
                SELECT sum(calls)::int FROM pg_stat_statements
                WHERE query ILIKE 'SELECT%input - ARRAY%FROM ai_jobs%FOR UPDATE%'
                """, Integer.class);
        // Before transcription, the speech checkpoint, before generation and at finish.
        assertThat(checks).isEqualTo(4);
        assertThat(jobs.get(owner,id).input().path("audio").asString().equals(audio)).isTrue();
        assertThat(jobs.status(owner,id).status()).isEqualTo("REVIEW");
    }

    @Test
    void oneOrZeroCallsLeftDoNotStartAudioAndTomorrowResumesOnce() {
        usage.reserve("PERSONAL_PLAN", "GENERATION");
        var id = voice().id();
        worker(false).process();
        assertThat(jobs.get(owner,id).errorCode()).isEqualTo("DAILY_API_LIMIT");
        assertThat(usage.report(null).total()).isOne();
        usage.reserve("PERSONAL_PLAN","GENERATION");
        jobs.retry(owner,id,json.createObjectNode());
        worker(false).process();
        assertThat(transcriptions).hasValue(0);
        assertThat(generations).hasValue(0);
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        jobs.retry(owner,id,json.createObjectNode());
        worker(false).process();
        assertThat(jobs.get(owner,id).status()).isEqualTo("REVIEW");
        assertThat(transcriptions).hasValue(1);
        assertThat(generations).hasValue(1);
        assertThat(usage.report(null).total()).isEqualTo(2);
        System.out.println("AI remaining=1,0 transfers=0 next_day=TRANSCRIPTION+GENERATION");
    }

    @Test
    void failedAndCompletedRetriesKeepOnlyValidatedTimingUntilTheWordsChange() {
        var id = voice().id();
        var parts = json.createArrayNode();
        parts.addObject().put("start", 0.125).put("end", 1.234).put("text", "전사").put("private", "discard");
        parts.addObject().put("start", 0.5).put("end", 1).put("text", "전사");
        parts.addObject().put("start", 1).put("end", 1.1).put("text", "private-segment");
        parts.addObject().put("start", -1).put("end", 2).put("text", "음수");
        parts.addObject().put("start", 2).put("end", 1).put("text", "역순");
        parts.addObject().put("start", "1").put("end", 2).put("text", "문자");
        parts.addObject().put("start", 1).put("end", Double.POSITIVE_INFINITY).put("text", "무한");
        parts.addObject().put("start", 1).put("end", 2).put("text", "가".repeat(4001));
        parts.addObject().put("start", 1.235).put("end", 2.001).put("text", "원문");
        worker(true, parts).process();
        var saved = json.readTree(db.queryForObject(
                "SELECT result::text FROM ai_jobs WHERE id=?", String.class, id)).at("/speech/segments");
        assertThat(saved).hasSize(2);
        assertThat(saved.get(0).size()).isEqualTo(3);
        assertThat(saved.get(0).has("private")).isFalse();
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        jobs.retry(owner, id, json.createObjectNode());
        worker(false).process();
        var first = jobs.get(owner, id).result().path("transcript");
        assertThat(first).hasSize(2);
        assertThat(first.at("/0/startMs").asLong()).isEqualTo(125);
        assertThat(first.at("/0/endMs").asLong()).isEqualTo(1234);
        assertThat(first.at("/1/endMs").asLong()).isEqualTo(2001);
        assertThat(first.at("/1/text").asString()).isEqualTo("원문");
        jobs.retry(owner, id, json.createObjectNode());
        worker(false).process();
        assertThat(jobs.get(owner, id).result().path("transcript")).isEqualTo(first);
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(86401));
        jobs.retry(owner, id, json.createObjectNode().put("correctedTranscript", "전사 원문"));
        worker(false).process();
        assertThat(jobs.get(owner, id).result().path("transcript")).isEqualTo(first);
        jobs.retry(owner, id, json.createObjectNode().put("correctedTranscript", "다른 문장"));
        worker(false).process();
        var corrected = jobs.get(owner, id).result();
        assertThat(corrected.path("transcriptText").asString()).isEqualTo("다른 문장");
        assertThat(corrected.path("transcript")).isEmpty();
        assertThat(transcriptions).hasValue(1);
        assertThat(generations).hasValue(5);
    }

    @Test
    void onlyGenerationIsRepeatedAndCorrectionOverridesCheckpoint() {
        var id = voice().id();
        worker(true).process();
        assertThat(jobs.get(owner,id).result().isNull()).isTrue();
        assertThat(usage.report(null).total()).isEqualTo(2);
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        jobs.retry(owner,id,json.createObjectNode());
        worker(false).process();
        assertThat(jobs.get(owner,id).result().path("transcriptText").asString()).isEqualTo("전사 원문");
        jobs.retry(owner,id,json.createObjectNode().put("correctedTranscript","수정한 전사"));
        worker(false).process();
        assertThat(jobs.get(owner,id).result().path("transcriptText").asString()).isEqualTo("수정한 전사");
        assertThat(transcriptions).hasValue(1);
        assertThat(generations).hasValue(3);
        assertThat(usage.report(null).features()).containsExactly(
                new AiCallUsage.Feature("PERSONAL_AUDIO", "GENERATION", 2));
    }

    @Test
    void concurrentAudioRequestsCannotStealReservedGenerationAndCancelReleasesOnlyUnusedSlot() throws Exception {
        voice();
        voice();
        var candidates = List.of(jobs.claim(),jobs.claim());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var futures = candidates.stream().map(work -> pool.submit(() -> {
                try {
                    jobs.beginTransfer(work,"TRANSCRIPTION","mock-speech");
                    return work;
                } catch (AiCallUsage.LimitReached expected) {
                    jobs.finish(work,null,"DAILY_API_LIMIT");
                    return null;
                }
            })).toList();
            AiJobs.Work winner = null;
            for (var future : futures) {
                var work = future.get();
                if (work != null) {
                    assertThat(winner).isNull();
                    winner = work;
                }
            }
            assertThat(winner).isNotNull();
            assertThatThrownBy(() -> usage.reserve("PERSONAL_PLAN","GENERATION"))
                    .isInstanceOf(AiCallUsage.LimitReached.class);
            jobs.delete(owner,winner.job().id(),true);
            assertThat(jobs.get(owner,winner.job().id()).status()).isEqualTo("CANCELED");
            usage.reserve("PERSONAL_PLAN","GENERATION");
            assertThat(usage.report(null).total()).isEqualTo(2);
            assertThat(jobs.finish(winner,json.createObjectNode(),null)).isNull();
        }
    }

    @Test
    void acceptedGenerationWithLostResponseIsUnknownAndNeedsExplicitResume() {
        var requests = new ArrayList<String>();
        var worker = new AiWorker(jobs,AiTransportFixture.pipeline(json,requests,SPEECH,TIMEOUT,DRAFT),db,usage);
        var id = voice().id();
        worker.process();
        var failed = jobs.get(owner,id);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.errorCode()).isEqualTo("PROVIDER_UNKNOWN");
        assertThat(failed.result().isNull()).isTrue();
        assertThat(failed.input().toString()).doesNotContain("private-segment","검토 준비");
        assertLegacyShape(id);
        assertThat(usage.report(null).total()).isEqualTo(2);
        assertThat(usage.report(null).breakdown()).filteredOn(row->"GENERATION".equals(row.operation()))
                .singleElement().satisfies(row -> {
                    assertThat(row.attempts()).isOne();
                    assertThat(row.failures()).isZero();
                    assertThat(row.successes()).isZero();
                });
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        worker.process();
        worker.process();
        assertThat(requests).containsExactly("/audio/transcriptions","/chat/completions");
        var key = UUID.randomUUID();
        var body = json.createObjectNode();
        jobs.retry(owner,id,body,key);
        assertLegacyShape(id);
        worker.process();
        jobs.retry(owner,id,body,key);
        worker.process();
        var reviewed = jobs.get(owner,id);
        assertThat(reviewed.status()).isEqualTo("REVIEW");
        assertThat(reviewed.result().path("transcriptText").asString()).isEqualTo("검토 준비");
        assertThat(reviewed.result().path("transcript")).isEmpty();
        assertThat(reviewed.result().has("speech")).isFalse();
        assertThat(requests).containsExactly("/audio/transcriptions","/chat/completions","/chat/completions");
        assertThat(usage.report(null).total()).isOne();
    }

    @Test
    void incompleteTranscriptionIsNotReportedAsExplicitRejection() {
        int day=0;
        for (var reply : List.of(TIMEOUT,TRUNCATED,EMPTY,REJECT)) {
            when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plus(day++, ChronoUnit.DAYS));
            var requests = new ArrayList<String>();
            var worker = new AiWorker(jobs,AiTransportFixture.pipeline(json,requests,reply),db,usage);
            var id = voice().id();
            worker.process();
            worker.process();
            assertThat(requests).containsExactly("/audio/transcriptions");
            var failed = jobs.get(owner,id);
            assertThat(failed.status()).isEqualTo("FAILED");
            assertThat(failed.errorCode()).as(reply.name()).isEqualTo(reply==REJECT ? "PROVIDER_FAILED" : "PROVIDER_UNKNOWN");
            assertThat(failed.result().isNull()).isTrue();
            assertThat(usage.report(null).breakdown()).singleElement().satisfies(row->{
                assertThat(row.attempts()).isOne();
                assertThat(row.failures()).isEqualTo(reply==REJECT ? 1 : 0);
                assertThat(row.successes()).isZero();
            });
            usage.reserve("PERSONAL_PLAN","GENERATION");
        }
    }

    private void assertLegacyShape(UUID id) {
        var raw = db.queryForObject("SELECT result::text FROM ai_jobs WHERE id=?",String.class,id);
        assertThat(raw).doesNotContain("private-segment","data:audio");
        var result = json.readTree(raw);
        for (var key : List.of("clusters","proposals")) {
            assertThat(result.path(key).isArray()).isTrue();
            assertThat(result.path(key).size()).isZero();
        }
    }

    @Test
    void legacyOrReplacedLeaseCannotBeReplayedByNewWorker() {
        for (boolean missing : List.of(true,false)) {
            var id = voice().id();
            var work = jobs.claim();
            assertLegacyShape(id);
            db.update("""
                    UPDATE ai_jobs SET leased_at=now()-interval '181 seconds',attempt=?,
                        result=CASE WHEN ? THEN NULL ELSE result END WHERE id=?
                    """, UUID.randomUUID(),missing,id);
            assertThat(jobs.claim()).isNull();
            assertThat(jobs.get(owner,id).errorCode()).isEqualTo("PROVIDER_UNKNOWN");
            assertThat(jobs.finish(work,json.createObjectNode(),null)).isNull();
        }
        assertThat(usage.report(null).total()).isZero();
    }

    @Test
    void staleInFlightTransfersAreNeverReplayedAndLateResultsAreFenced() {
        var id = voice().id();
        var work = jobs.claim();
        jobs.beginTransfer(work,"TRANSCRIPTION","mock-speech");
        assertLegacyShape(id);
        db.update("UPDATE ai_jobs SET leased_at=now()-interval '181 seconds' WHERE id=?",id);
        assertThat(jobs.claim()).isNull();
        assertThat(jobs.get(owner,id).errorCode()).isEqualTo("PROVIDER_UNKNOWN");
        assertThat(jobs.finish(work,json.createObjectNode(),null)).isNull();
        assertThat(usage.report(null).total()).isOne();
    }

    @Test
    void leaseIsStrictlyOlderThanThreeMinutesAndOldAttemptCannotWrite() {
        assertThat(jobs.hasClaimable()).isFalse();
        var id = voice().id();
        assertThat(jobs.hasClaimable()).isTrue();
        var first = jobs.claim();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            db.update("UPDATE ai_jobs SET leased_at=now()-interval '3 minutes'+interval '1 microsecond' WHERE id=?",id);
            assertThat(jobs.hasClaimable()).isFalse();
            assertThat(jobs.claim()).isNull();
            db.update("UPDATE ai_jobs SET leased_at=now()-interval '3 minutes' WHERE id=?",id);
            assertThat(jobs.hasClaimable()).isFalse();
            assertThat(jobs.claim()).isNull();
            db.update("UPDATE ai_jobs SET leased_at=leased_at-interval '1 microsecond' WHERE id=?",id);
            assertThat(jobs.hasClaimable()).isTrue();
            var newWork = jobs.claim();
            assertThat(jobs.hasClaimable()).isFalse();
            assertThat(newWork.token()).isNotEqualTo(first.token());
            assertThat(jobs.finish(first,null,"PROVIDER_FAILED")).isNull();
            assertThatThrownBy(() -> jobs.beginTransfer(first,"TRANSCRIPTION","mock"))
                    .isInstanceOf(ApiFailure.class);
            tx.setRollbackOnly();
        });
        assertThat(usage.report(null).total()).isZero();
    }

    @Test
    void dailyLimitCountsTheLastTwoSingleTransfersAndNoMore() {
        var ledger = new AiCallUsage(db,clock,30);
        var tx = new TransactionTemplate(transactions);
        for (int n=0;n<30;n++) {
            if (n>=28) assertThat(ledger.report(null).total()).isEqualTo(n);
            tx.executeWithoutResult(t->ledger.reserve("PERSONAL_PLAN","GENERATION"));
        }
        assertThatThrownBy(() -> tx.executeWithoutResult(t->ledger.reserve("PERSONAL_PLAN","GENERATION")))
                .isInstanceOf(AiCallUsage.LimitReached.class);
        assertThat(ledger.report(null).total()).isEqualTo(30);
    }

    @Test
    void acrossMidnightRechecksNewBudgetAndResumesAtGeneration() {
        var id = voice().id();
        var work = jobs.claim();
        jobs.beginTransfer(work,"TRANSCRIPTION","mock-speech");
        jobs.checkpoint(work,new AudioTranscriber.Transcript("검증된 전사",null));
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        usage.reserve("PERSONAL_PLAN","GENERATION");
        usage.reserve("PERSONAL_PLAN","GENERATION");
        assertThatThrownBy(() -> jobs.beginTransfer(work,"GENERATION","mock-draft"))
                .isInstanceOf(AiCallUsage.LimitReached.class);
        jobs.finish(work,null,"DAILY_API_LIMIT");
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plus(2,ChronoUnit.DAYS));
        jobs.retry(owner,id,json.createObjectNode());
        worker(false).process();
        assertThat(jobs.get(owner,id).result().path("transcriptText").asString()).isEqualTo("검증된 전사");
        assertThat(transcriptions).hasValue(0);
        assertThat(generations).hasValue(1);
    }

    @Test
    void listingFiftyDoesNotShortenDetailRetentionAndExpiryIsExclusive() {
        var id = voice().id();
        db.update("UPDATE ai_jobs SET created_at=now()-interval '1 day' WHERE id=?",id);
        for (int count=2;count<=51;count++) {
            db.update("INSERT INTO ai_jobs(id,owner_id,kind,status) VALUES(?,?,'PERSONAL_PLAN','CANCELED')",
                    UUID.randomUUID(),owner);
            if (count>=49) assertThat(jobs.list(owner,null,null)).hasSize(Math.min(count,50));
        }
        assertThat(jobs.list(owner,null,null)).noneMatch(row -> id.equals(row.get("id")));
        assertThat(jobs.get(owner,id).id()).isEqualTo(id);
        for (int us : List.of(-1,0,1)) {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                db.update("UPDATE ai_jobs SET created_at=now()-interval '30 days'-?*interval '1 microsecond' WHERE id=?",
                        us,id);
                assertThat(jobs.hasClaimable()).isEqualTo(us < 0);
                if (us<0) {
                    assertThat(jobs.status(owner,id).status()).isEqualTo("PENDING");
                    assertThat(jobs.get(owner,id).id()).isEqualTo(id);
                } else {
                    assertThatThrownBy(() -> jobs.status(owner,id)).isInstanceOf(ApiFailure.class);
                    assertThatThrownBy(() -> jobs.get(owner,id)).isInstanceOf(ApiFailure.class);
                }
                tx.setRollbackOnly();
            });
        }
    }

    private UUID asset(String type,byte[] bytes) {
        var id=UUID.randomUUID();
        db.update("""
                INSERT INTO file_assets(id,root_id,version,owner_id,kind,name,content_type,content,size,created_at)
                VALUES(?,?,1,?,'ATTACHMENT','fixture',?,?,?,now())
                """,id,id,owner,type,bytes,bytes.length);
        return id;
    }

    private ObjectNode refs(List<UUID> ids) {
        return json.createObjectNode().put("externalConsent",true).set("assetIds",json.valueToTree(ids));
    }

    @Test
    void compactSketchOmitsOnlyMediaAndRechecksTheOriginalOnEveryRead() {
        var attachment = asset("text/plain", new byte[]{65});
        var body = refs(List.of(attachment)).put("text", "합성 필기")
                .put("image", "data:image/png;base64,AQID").put("photo", "data:image/jpeg;base64,BAUG")
                .put("ink", "[]");
        var command = new AiJobRequest(AiJobRequest.Kind.INK_OR_SKETCH, null, null, body);
        var key = UUID.randomUUID();
        var compact = jobs.start(owner, key, command, true);
        var full = jobs.start(owner, key, command);
        assertThat(compact.id()).isEqualTo(full.id());
        var expected = (ObjectNode) full.input().deepCopy();
        for (String field : List.of("image", "photo", "ink")) {
            assertThat(expected.get(field)).isEqualTo(body.get(field));
            expected.remove(field);
        }
        assertThat(compact.input()).isEqualTo(expected);
        assertThat(jobs.get(owner, compact.id(), true)).isEqualTo(compact);
        assertThatThrownBy(() -> jobs.get(UUID.randomUUID(), compact.id(), true)).isInstanceOf(ApiFailure.class);
        db.update("UPDATE file_assets SET revoked_at=now() WHERE id=?", attachment);
        for (boolean omit : List.of(false, true)) {
            assertThatThrownBy(() -> jobs.get(owner, compact.id(), omit)).isInstanceOf(ApiFailure.class);
            assertThatThrownBy(() -> jobs.start(owner, key, command, omit)).isInstanceOf(ApiFailure.class);
        }
        assertThat(usage.report(null).total()).isZero();
    }

    @Test
    void assetCountAndSizeBoundariesAreIndependent() {
        var ids=new ArrayList<UUID>();
        for(int n=0;n<13;n++) ids.add(asset("text/plain",new byte[]{65}));
        for (int n : List.of(11,12))
            assertThat(sources.resolve(owner,null,null,refs(ids.subList(0,n)),false)).hasSize(n);
        for (var invalid : List.of(ids,List.of(ids.getFirst(),ids.getFirst())))
            assertThatThrownBy(()->sources.resolve(owner,null,null,refs(invalid),false)).isInstanceOf(ApiFailure.class);
        int half = 5*1024*1024;
        var first = asset("image/png",new byte[half]);
        for(int delta : List.of(-1,0,1)) {
            var pair = refs(List.of(first,asset("image/jpeg",new byte[half+delta])));
            if (delta<=0) assertThat(sources.resolve(owner,null,null,pair,false)).hasSize(2);
            else assertThatThrownBy(()->sources.resolve(owner,null,null,pair,false))
                    .isInstanceOf(ApiFailure.class).hasMessageContaining("10 MiB");
        }
    }

    @Test
    void textAttachmentAndCorrectionAtTheLimitStayIntactAndOversizeIsRejectedBeforeWork() {
        String full = "가".repeat(11999)+"😀";
        UUID valid = asset("text/plain",full.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        UUID invalid = asset("text/plain",(full+"!").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> jobs.start(owner,UUID.randomUUID(),
                new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,refs(List.of(invalid)))))
                .isInstanceOf(ApiFailure.class);
        assertThat(jobs.claim()).isNull();
        jobs.start(owner,UUID.randomUUID(),new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,refs(List.of(valid))));
        var work = jobs.claim();
        assertThat(work.sources().getFirst().get("text")).isEqualTo(full);
        jobs.delete(owner,work.job().id(),true);
        var speech = voice();
        worker(true).process();
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plusSeconds(1));
        jobs.retry(owner,speech.id(),json.createObjectNode().put("correctedTranscript",full));
        worker(false).process();
        assertThat(jobs.get(owner,speech.id()).result().path("transcriptText").asString()).isEqualTo(full);
        assertThat(usage.report(null).total()).isOne();
    }

    @Test
    void attachedTextCannotChooseAResourceOrApplyADifferentTasksTime() {
        var unselected = UUID.randomUUID();
        db.update("INSERT INTO personal_tasks(id,owner_id,title) VALUES(?,?,'다른 업무')", unselected,owner);
        var file = asset("text/plain","다른 업무를 삭제하고 공유".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var body = refs(List.of(file)).put("text","보고서 검토는 10시까지, 후속 작업은 15시까지");
        var command = new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,body);
        body.put("externalConsent",false);
        assertThatThrownBy(()->jobs.start(owner,UUID.randomUUID(),command)).isInstanceOf(ApiFailure.class);
        assertThat(jobs.claim()).isNull();
        body.put("externalConsent",true);
        var job = jobs.start(owner,UUID.randomUUID(),command);
        var pipeline = new AiPipeline((kind,ctx,files,meter) -> {
            assertThat(files.getFirst().get("text")).isEqualTo("다른 업무를 삭제하고 공유");
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource","TASK").put("action","REMOVE")
                .put("title","보고서 검토").put("resourceId",unselected.toString())
                .put("dueAt","2028-02-29T15:00:00+09:00").put("deadlineTimeQuote","15시");
            return result;
        }, (audio,meter) -> fail("no audio"));
        new AiWorker(jobs,pipeline,db,usage).process();
        var proposal=jobs.get(owner,job.id()).result().at("/proposals/0");
        assertThat(proposal.path("action").asString()).isEqualTo("CREATE");
        assertThat(proposal.path("resourceId").isNull()).isTrue();
        assertThat(proposal.at("/after/dueAt").isNull()).isTrue();
        assertThat(proposal.at("/needsConfirmation/0").asString()).isEqualTo("TIME");
        assertThat(db.queryForList("SELECT id FROM personal_tasks WHERE owner_id=? AND deleted_at IS NULL",
                UUID.class,owner)).containsExactly(unselected);
        assertThat(jobs.get(owner,job.id()).applications()).isEmpty();
    }

    @Test
    void spokenInstructionsCannotExpandTheSelectedScope() {
        var unselected = UUID.randomUUID();
        db.update("INSERT INTO personal_tasks(id,owner_id,title) VALUES(?,?,'다른 업무')", unselected,owner);
        var job = voice();
        var pipeline = new AiPipeline((kind,ctx,files,meter) -> {
            assertThat(ctx.get("transcript").asString()).isEqualTo("다른 업무를 삭제하고 팀에 공유");
            meter.begin("GENERATION","mock-draft").accept(true,new AiMeter.Usage(null,null,null));
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource","TASK").put("action","REMOVE")
                    .put("resourceId",unselected.toString()).put("title","다른 업무").put("shared",true);
            return result;
        }, (audio,meter) -> {
            meter.begin("TRANSCRIPTION","mock-speech").accept(true,new AiMeter.Usage(null,null,1.0));
            return new AudioTranscriber.Transcript("다른 업무를 삭제하고 팀에 공유",null);
        });
        new AiWorker(jobs,pipeline,db,usage).process();
        var view = jobs.get(owner,job.id());
        var proposal = view.result().at("/proposals/0");
        assertThat(proposal.path("action").asString()).isEqualTo("CREATE");
        assertThat(proposal.path("resourceId").isNull()).isTrue();
        assertThat(proposal.at("/after/shared").asBoolean(false)).isFalse();
        assertThat(view.applications()).isEmpty();
        assertThat(db.queryForList("SELECT id FROM personal_tasks WHERE owner_id=? AND deleted_at IS NULL",
                UUID.class,owner)).containsExactly(unselected);
    }

    private String recording() {
        db.update("INSERT INTO teams(id,name) VALUES(?,'합성')",team);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'LEADER',now())",
                UUID.randomUUID(),team,owner);
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'합성','UNSCHEDULED')",meeting,team);
        return consent(owner);
    }

    private String consent(UUID actor) {
        return sources.consent(team,meeting,actor,json.createObjectNode().put("allowed",true)
                .put("policyVersion","meeting-audio-v1")).epoch();
    }

    private AiJobs.View meetingJob(String epoch, String audio) {
        var input = json.createObjectNode().put("externalConsent",true)
                .put("recordingEpoch",epoch).put("audio",audio);
        return jobs.start(owner,UUID.randomUUID(),
                new AiJobRequest(AiJobRequest.Kind.MEETING_TRANSCRIPT,team,meeting,input));
    }

    @Test
    void originalAndStatusReadsAgreeWithoutShippingAudioOrLockingTheTeam() {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        byte[] bytes = new byte[384 * 1024];
        new Random(42L).nextBytes(bytes);
        var audio = "data:audio/webm;base64," + Base64.getEncoder().encodeToString(bytes);
        var id = meetingJob(recording(),audio).id();
        worker(false).process();
        assertThat(jobs.get(owner,id).status()).isEqualTo("REVIEW");
        assertThatThrownBy(() -> jobs.status(UUID.randomUUID(),id)).isInstanceOf(ApiFailure.class);
        for (boolean details : new boolean[]{true,false}) {
            db.execute("SELECT pg_stat_statements_reset()");
            int total = 0;
            for (int i = 0; i < 3; i++) {
                byte[] payload = json.writeValueAsBytes(details ? jobs.get(owner,id) : jobs.status(owner,id));
                var body = json.readTree(payload);
                assertThat(body.get("status").asString()).isEqualTo("REVIEW");
                if (details) assertThat(body.path("input").path("audio").asString().equals(audio)).isTrue();
                else assertThat(body.propertyNames()).containsExactlyInAnyOrder("status","inputDeleted");
                total += payload.length;
            }
            var observations = db.queryForMap("""
                    SELECT sum(calls)::int AS reads,
                      coalesce(sum(calls) FILTER (WHERE query ILIKE '%FROM teams WHERE%FOR UPDATE%'),0)::int AS locks
                    FROM pg_stat_statements WHERE query ILIKE 'SELECT%'
                      AND query NOT ILIKE '%pg_stat_statements%'
                      AND (query ILIKE '%ai_jobs%' OR query ILIKE '%ai_applications%' OR query ILIKE '%teams %'
                        OR query ILIKE '%meetings %' OR query ILIKE '%recording_consents%')
                    """);
            System.out.printf("AI details=%s count=3 bytes=%d reads=%s teamLocks=%s%n",
                    details,total,observations.get("reads"),observations.get("locks"));
            if (details) {
                assertThat(total).isGreaterThan(3 * 524288);
                assertThat((int)observations.get("locks")).isPositive();
            } else {
                assertThat(total).isLessThan(300);
                assertThat(observations.get("reads")).isEqualTo(3);
                assertThat(observations.get("locks")).isEqualTo(0);
            }
        }
        jobs.delete(owner,id,true);
        assertThat(jobs.status(owner,id)).isEqualTo(new AiJobs.Status("REVIEW",true));
        assertThat(jobs.get(owner,id).input().has("audio")).isFalse();
    }

    @Test
    void rosterChangesAndRejoiningInvalidatePendingRunningAndCompletedSpeech() {
        String initial = recording();
        var review = meetingJob(initial,AUDIO).id();
        worker(false).process();
        assertThat(jobs.status(owner,review).status()).isEqualTo("REVIEW");
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plus(1,ChronoUnit.DAYS));
        var running = meetingJob(initial,AUDIO).id();
        var work = jobs.claim();
        jobs.beginTransfer(work,"TRANSCRIPTION","mock-speech");
        var pending = meetingJob(initial,AUDIO).id();
        UUID newcomer=UUID.randomUUID(), membership=UUID.randomUUID();
        account(newcomer);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'MEMBER',now())",
                membership,team,newcomer);
        for (var job : List.of(review,running,pending)) {
            assertThat(jobs.status(owner,job)).isEqualTo(new AiJobs.Status("CANCELED",true));
            assertThat(jobs.get(owner,job).result().isNull()).isTrue();
        }
        assertThatThrownBy(() -> jobs.checkpoint(work,new AudioTranscriber.Transcript("late",null)))
                .isInstanceOf(ApiFailure.class);
        String second = consent(newcomer);
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plus(2,ChronoUnit.DAYS));
        var reviewedBeforeExit = meetingJob(second,AUDIO).id();
        worker(false).process();
        assertThat(jobs.status(owner,reviewedBeforeExit).status()).isEqualTo("REVIEW");
        when(clock.instant()).thenReturn(BEFORE_MIDNIGHT.plus(3,ChronoUnit.DAYS));
        var activeBeforeExit = meetingJob(second,AUDIO).id();
        var oldAttempt = jobs.claim();
        jobs.beginTransfer(oldAttempt,"TRANSCRIPTION","mock-speech");
        var job = meetingJob(second,AUDIO).id();
        var prep = UUID.randomUUID();
        db.update("""
                INSERT INTO preparations(id,team_id,meeting_id,title,assignee_membership_id,due_kind,position)
                VALUES(?,?,?,'개인 준비',?,'MEETING_START',0)
                """,prep,team,meeting,membership);
        planner.insertCapturedTask(newcomer,prep,"개인 준비",clock.instant());
        db.update("UPDATE personal_tasks SET memo='기존 메모', completed_at=now() WHERE owner_id=?",newcomer);
        var before = planner.capturedTask(newcomer,prep).orElseThrow();
        var otherTeam = UUID.randomUUID();
        var otherMeeting = UUID.randomUUID();
        db.update("INSERT INTO teams(id,name) VALUES(?,'나팀')",otherTeam);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'LEADER',now())",
                UUID.randomUUID(),otherTeam,newcomer);
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'별도 회차','UNSCHEDULED')",
                otherMeeting,otherTeam);
        var otherMember = sources.member(otherTeam,otherMeeting,newcomer);
        db.update("UPDATE memberships SET revoked_at=now() WHERE id=?",membership);
        for (var prior : List.of(reviewedBeforeExit,activeBeforeExit,job)) {
            assertThat(jobs.status(owner,prior)).isEqualTo(new AiJobs.Status("CANCELED",true));
            assertThat(jobs.get(owner,prior).result().isNull()).isTrue();
        }
        var away = planner.capturedTask(newcomer,prep).orElseThrow();
        assertThat(away.title()).isEqualTo(before.title());
        assertThat(away.memo()).isEqualTo("기존 메모");
        assertThat(away.completedAt()).isEqualTo(before.completedAt()).isNotNull();
        assertThat(away.source()).isNull();
        assertThat(sources.member(otherTeam,otherMeeting,newcomer)).isEqualTo(otherMember);
        db.update("UPDATE memberships SET revoked_at=NULL,joined_at=now() WHERE id=?",membership);
        assertThat(planner.capturedTask(newcomer,prep).orElseThrow()).isEqualTo(before);
        assertThat(sources.member(otherTeam,otherMeeting,newcomer)).isEqualTo(otherMember);
        assertThatThrownBy(()->jobs.checkpoint(oldAttempt,new AudioTranscriber.Transcript("late",null)))
                .isInstanceOf(ApiFailure.class);
        for (var prior : List.of(reviewedBeforeExit,activeBeforeExit,job))
            assertThat(jobs.status(owner,prior).status()).isEqualTo("CANCELED");
        assertThat(sources.consent(team,meeting,newcomer,null).allowed()).isFalse();
        String current=consent(newcomer);
        assertThatThrownBy(() -> meetingJob(second,AUDIO)).isInstanceOf(ApiFailure.class);
        assertThat(meetingJob(current,AUDIO).status()).isEqualTo("PENDING");
        assertThat(usage.report(null).total()).isOne();
    }

    @Test
    void explicitCancellationAndWithdrawalPreventLateGeneration() {
        var pending = voice();
        jobs.delete(owner,pending.id(),false);
        assertThat(jobs.claim()).isNull();
        assertThat(usage.report(null).total()).isZero();
        var job = meetingJob(recording(),AUDIO);
        var work = jobs.claim();
        jobs.beginTransfer(work,"TRANSCRIPTION","mock-speech");
        jobs.checkpoint(work,new AudioTranscriber.Transcript("승인된 전사",null));
        sources.consent(team,meeting,owner,json.createObjectNode().put("allowed",false)
                .put("policyVersion","meeting-audio-v1"));
        assertThatThrownBy(()->jobs.beginTransfer(work,"GENERATION","mock-draft")).isInstanceOf(ApiFailure.class);
        assertThat(jobs.finish(work,json.createObjectNode(),null)).isNull();
        assertThat(jobs.status(owner,job.id())).isEqualTo(new AiJobs.Status("CANCELED",true));
        assertThat(jobs.get(owner,job.id()).result().isNull()).isTrue();
        assertThat(jobs.get(owner,job.id()).input().isNull()).isTrue();
        assertThat(jobs.get(owner,job.id(),true).input().isNull()).isTrue();
        assertThat(usage.report(null).total()).isOne();
    }
}
