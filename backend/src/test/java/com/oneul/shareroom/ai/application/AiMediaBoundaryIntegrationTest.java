package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.ai.infrastructure.AiTransportFixture;
import com.oneul.shareroom.auth.AccountOidcUser;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.oneul.shareroom.ai.infrastructure.AiTransportFixture.Reply.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"shareroom.ai.worker.enabled=false", "shareroom.ai.paused=false",
        "shareroom.ai.api-key=", "shareroom.ai.api-key-file=", "SHAREROOM_AI_DAILY_CALL_LIMIT=2",
        "shareroom.budgets.ai=enforce", "spring.datasource.hikari.maximum-pool-size=4",
        "google.client.id=false", "spring.session.jdbc.cleanup-cron=-",
        "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false"})
class AiMediaBoundaryIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    @Autowired WebApplicationContext context;
    @Autowired AiJobs jobs;
    @Autowired AiCallUsage usage;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private static final String PATH = "/api/ai/jobs";
    private final UUID owner = UUID.randomUUID();
    private final List<String> transfers = new ArrayList<>();
    private MockMvc mvc;

    @BeforeEach
    void authenticatedOwner() {
        db.execute("TRUNCATE ai_jobs, ai_api_days CASCADE");
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                owner, owner.toString());
        var user = mock(AccountOidcUser.class);
        when(user.getAccountId()).thenReturn(owner);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    private ObjectNode document() {
        return json.createObjectNode().put("kind","PERSONAL_PLAN").put("externalConsent",true)
                .put("fieldAssist","document").put("text","공원 산책")
                .put("editInstruction","공원을 정원으로 바꿔 주세요").put("editKind","text");
    }

    @Test
    void documentReviewOnlyTransfersAnExcerptOnceAndNeverAppliesToPlanner() throws Exception {
        var key = UUID.randomUUID();
        var body = document().put("text", "공원 산책".repeat(300));
        var create = post(PATH + "?omitMedia=1").header("Idempotency-Key",key)
                .contentType("application/json").content(json.writeValueAsBytes(body));
        var accepted = json.readTree(mvc.perform(create).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsByteArray());
        var id = UUID.fromString(accepted.path("id").asString());
        assertThat(accepted.at("/input/fieldAssist").asString()).isEqualTo("document");
        assertThat(accepted.path("input").has("text")).isFalse();
        assertThat(accepted.path("input").has("editInstruction")).isFalse();
        var worker = new AiWorker(jobs, new AiPipeline((kind, context, files, meter) -> {
            assertThat(files).isEmpty();
            assertThat(context.path("text")).isEqualTo(body.path("text"));
            assertThat(context.path("editInstruction")).isEqualTo(body.path("editInstruction"));
            meter.begin("GENERATION","fixture").accept(true, new AiMeter.Usage(16L,8L,null));
            var answer = json.createObjectNode().put("fieldSuggestion","정원 산책");
            answer.putArray("items").addObject().put("resource","TASK").put("title","무시");
            return answer;
        }, (data, meter) -> { throw new AssertionError("no transcription"); }), db, usage);
        worker.process();
        var again = json.readTree(mvc.perform(create).andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsByteArray());
        var small = json.readTree(mvc.perform(get(PATH + "/" + id + "?omitMedia=1")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(again).isEqualTo(small);
        assertThat(small.path("status").asString()).isEqualTo("REVIEW");
        assertThat(small.at("/result/fieldSuggestion").asString()).isEqualTo("정원 산책");
        assertThat(small.at("/result/proposals").isEmpty()).isTrue();
        assertThat(small.path("input")).isEqualTo(accepted.path("input"));
        var full = jobs.get(owner,id);
        assertThat(full.input().path("text")).isEqualTo(body.path("text"));
        assertThat(full.input().path("editInstruction")).isEqualTo(body.path("editInstruction"));
        assertThat(json.writeValueAsBytes(small).length).isLessThan(700);
        assertThat(jobs.claim()).isNull();
        assertThat(usage.report(null).total()).isOne();
        var retry = jobs.retry(owner,id,json.createObjectNode(),UUID.randomUUID(),true);
        assertThat(retry.input()).isEqualTo(small.path("input"));
        worker.process();
        assertThat(usage.report(null).total()).isEqualTo(2);
        assertThat(jobs.get(owner,id).status()).isEqualTo("REVIEW");
        jobs.delete(owner,id,true);
        assertThat(jobs.get(owner,id,true).input().path("deleted").asBoolean()).isTrue();
        assertThat(jobs.get(owner,id).input().has("editInstruction")).isFalse();
    }

    @Test
    void documentRequiresConsentAndRejectsFileIdsBeforeAnySideEffects() throws Exception {
        var before = effects();
        for (var invalid : List.of(document().put("externalConsent",false), document().put("teamId",""),
                document().put("assetIds",UUID.randomUUID().toString()), document().putNull("targetId"),
                document().put("editKind","formula"), document().put("fieldAssist","text"))) {
            var result = invalid.path("externalConsent").asBoolean() ? 400 : 403;
            mvc.perform(post(PATH).header("Idempotency-Key",UUID.randomUUID()).contentType("application/json")
                    .content(json.writeValueAsBytes(invalid))).andExpect(status().is(result));
            assertThat(effects()).isEqualTo(before);
        }
    }

    @ParameterizedTest
    @CsvSource({"text,정원 산책,REVIEW", "text,tooLong,FAILED", "number,-275.50,REVIEW",
            "number,=B2*2,FAILED", "number,1234567890123456,FAILED", "number,5원,FAILED"})
    void onlyValidReplacementsCanBeReviewed(String kind, String raw, String status) throws Exception {
        var value = raw.equals("tooLong") ? "가".repeat(2001) : raw;
        var body = document().put("editKind",kind).put("text","13200");
        var accepted = json.readTree(mvc.perform(post(PATH).header("Idempotency-Key",UUID.randomUUID())
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsByteArray());
        var id = UUID.fromString(accepted.path("id").asString());
        jobs.finish(jobs.claim(),json.createObjectNode().put("fieldSuggestion",value),null);
        var result = jobs.get(owner,id,true);
        assertThat(result.status()).isEqualTo(status);
        if (status.equals("FAILED")) assertThat(result.result().isNull()).isTrue();
        else assertThat(result.result().path("fieldSuggestion").asString()).isEqualTo(value);
    }

    @ParameterizedTest(name = "B26 {0} bytes={1} URL={2} HTTP={3}")
    @CsvSource({"audio,5999982,7999998,202", "audio,5999984,8000002,400",
                "image,4499982,5999998,202", "image,4499983,6000002,400",
                "photo,2999982,3999998,202", "photo,2999983,4000002,400"})
    void media(String field, int bytes, int length, int expected) throws Exception {
        boolean audio = field.equals("audio");
        var body = json.createObjectNode().put("externalConsent",true)
                .put("kind",audio ? "PERSONAL_AUDIO" : "INK_OR_SKETCH");
        // The browser sends the original photo and a separate rendered canvas.
        if (field.equals("photo")) body.put("image",data("image/png",png(128)));
        String url = audio ? data("audio/wav", wav(bytes)) : data("image/png", png(bytes));
        assertThat(url.length()).isEqualTo(length);
        body.put(field,url);
        var review = submit(body,expected);
        if (expected == 202) {
            assertThat(review.path("input").path(field).asString("").equals(url)).isTrue();
            if (audio) assertThat(review.at("/result/transcriptText").asString()).isEqualTo("검토 준비");
        }
    }

    @ParameterizedTest(name = "B27 count={0} duplicate={1} HTTP={2}")
    @CsvSource({"11,false,202","12,false,202","13,false,400","2,true,400"})
    void numberOfReferences(int count, boolean duplicate, int expected) throws Exception {
        var ids = new ArrayList<UUID>();
        for (int i=0; i<count; i++)
            ids.add(duplicate && i>0 ? ids.getFirst() : asset("text/plain",new byte[]{(byte)('A'+i)}));
        references(ids, count, expected);
    }

    @ParameterizedTest(name = "B28 bytes={0} HTTP={1}")
    @CsvSource({"10485759,202","10485760,202","10485761,413"})
    void combinedReferenceBytes(int total, int expected) throws Exception {
        int half = 5 * 1024 * 1024;
        var ids = List.of(asset("image/png",png(half)), asset("image/png",png(total-half)));
        assertThat(db.queryForObject("SELECT sum(octet_length(content)) FROM file_assets WHERE owner_id=?",
                Long.class,owner)).isEqualTo(total);
        references(ids, total, expected);
    }

    private void references(List<UUID> ids, int bytes, int expected) throws Exception {
        var body = json.createObjectNode().put("externalConsent",true).put("kind","PERSONAL_PLAN");
        body.set("assetIds",json.valueToTree(ids));
        var review = submit(body,expected);
        if (expected != 202) return;
        var input = review.path("input");
        assertThat(input.path("assetIds")).isEqualTo(body.path("assetIds"));
        var sources = input.path("sources");
        assertThat(sources.size()).isEqualTo(ids.size());
        for (int i=0; i<ids.size(); i++)
            assertThat(sources.path(i).path("id").asString()).isEqualTo(ids.get(i).toString());
        assertThat(sources.valueStream().mapToInt(source -> source.path("size").asInt()).sum()).isEqualTo(bytes);
    }

    private JsonNode submit(ObjectNode body, int expected) throws Exception {
        boolean voice = body.has("audio");
        var pipeline = voice ? AiTransportFixture.pipeline(json, transfers, SPEECH, DRAFT)
                : AiTransportFixture.pipeline(json, transfers, DRAFT);
        var worker = new AiWorker(jobs, pipeline, db, usage);
        var before = effects();
        var key = UUID.randomUUID();
        var response = mvc.perform(post(PATH).header("Idempotency-Key",key)
                        .contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().is(expected)).andReturn().getResponse();
        var result = json.readTree(response.getContentAsByteArray());
        if (expected != 202) {
            assertThat(result.path("code").asString()).isEqualTo(expected == 413 ? "FILE_TOO_LARGE" : "VALIDATION_FAILED");
            assertThat(effects()).isEqualTo(before);
            worker.process();
            assertThat(effects()).isEqualTo(before);
            assertThat(transfers).isEmpty();
            assertThat(jobs.claim()).isNull();
            return result;
        }
        var id = UUID.fromString(result.path("id").asString());
        assertThat(result.path("status").asString()).isEqualTo("PENDING");
        assertThat(jobs.status(owner,id).status()).isEqualTo("PENDING");
        assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE actor_id=? AND request_key=?",
                Integer.class,owner,key)).isOne();
        worker.process();
        assertThat(transfers).isEqualTo(voice ? List.of("/audio/transcriptions","/chat/completions")
                : List.of("/chat/completions"));
        assertThat(db.queryForObject("SELECT count(*) FROM ai_call_attempts WHERE succeeded",Integer.class))
                .isEqualTo(transfers.size());
        var review = json.readTree(mvc.perform(get(PATH + "/" + id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
        assertThat(review.path("status").asString()).isEqualTo("REVIEW");
        assertThat(review.at("/result/proposals/0/after/title").asString()).isEqualTo("검토 준비");
        assertThat(jobs.claim()).isNull();
        return review;
    }

    private Map<String,Object> effects() {
        return db.queryForMap("""
                SELECT (SELECT count(*) FROM write_requests WHERE actor_id=?) AS keys,
                       (SELECT count(*) FROM file_assets WHERE owner_id=?) AS assets,
                       (SELECT count(*) FROM personal_tasks WHERE owner_id=?) AS tasks,
                       (SELECT count(*) FROM ai_jobs) AS jobs,
                       (SELECT count(*) FROM ai_jobs WHERE status IN ('PENDING','RUNNING')) AS pending,
                       (SELECT count(*) FROM ai_call_attempts) AS attempts,
                       (SELECT coalesce(sum(calls),0) FROM ai_api_days) AS calls
                """,owner,owner,owner);
    }

    private UUID asset(String type, byte[] bytes) {
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO file_assets(id,root_id,version,owner_id,kind,name,content_type,content,size,created_at)
                VALUES(?,?,1,?,'ATTACHMENT','fixture',?,?,?,now())
                """,id,id,owner,type,bytes,bytes.length);
        return id;
    }

    private static String data(String type, byte[] bytes) {
        return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private static byte[] wav(int size) throws Exception {
        var format = new AudioFormat(16000, 16, 1, true, false);
        var out = new ByteArrayOutputStream(size);
        try (var silence = new AudioInputStream(new ByteArrayInputStream(new byte[size-44]),format,(size-44)/2)) {
            AudioSystem.write(silence, AudioFileFormat.Type.WAVE, out);
        }
        assertThat(out.size()).isEqualTo(size);
        return out.toByteArray();
    }

    private static byte[] png(int size) throws Exception {
        // Add a private ancillary chunk with a valid CRC before IEND. Vary encoded
        // size independently of pixel count and verify the result is still readable.
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1,1,BufferedImage.TYPE_INT_RGB),"png",out);
        var original = out.toByteArray();
        int end = original.length - 12, padding = size - original.length - 12;
        var png = ByteBuffer.allocate(size);
        png.put(original,0,end).putInt(padding).putInt(0x66695874); // fiXt
        png.position(png.position()+padding);
        var crc = new CRC32();
        crc.update(png.array(),end+4,padding+4);
        png.putInt((int)crc.getValue()).put(original,end,12);
        assertThat(ImageIO.read(new ByteArrayInputStream(png.array())).getWidth()).isOne();
        return png.array();
    }
}
