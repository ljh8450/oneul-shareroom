package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.domain.AiValues;
import com.oneul.shareroom.api.ApiFailure;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.*;

class AiEvidenceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiMeter unused = (op, model) -> fail("Unexpected external transfer");

    private ObjectNode task(String quote, String time) {
        return json.createObjectNode().put("title","보고서 검토").put("resource","TASK")
                .put("deadlineTimeQuote",quote).put("dueAt","2028-02-29T"+time+":00+09:00");
    }

    @Test
    void unrelatedTimesAreRemovedAndRequireExplicitConfirmation() {
        String memo = "보고서 검토는 10시까지, 후속 작업은 15시까지";
        for (String[] invalid : List.of(
                new String[]{memo,"15시","15:00"},
                new String[]{memo,"10시","15:00"},
                new String[]{"보고서 검토는 10시까지, 보고서 검토는 15시까지","15시","15:00"},
                new String[]{"보고서 검토는 오전 10시에 시작","오전 10시","10:00"},
                new String[]{"보고서 검토는 오후 세 시 반까지","세 시","03:00"},
                new String[]{"보고서 검토는 15시까지","5시","05:00"},
                new String[]{"보고서 검토는 2월 29일까지","2월 29일까지","00:00"})) {
            var item = task(invalid[1],invalid[2]).put("evidence",invalid[1]);
            AiPipeline.verifyDeadline(item,invalid[0],null,List.of());
            assertThat(item.path("dueAt").isNull()).as(invalid[0]).isTrue();
            assertThat(item.has("evidence")).isFalse();
            assertThat(item.at("/needsConfirmation/0").asString()).isEqualTo("TIME");
        }
        var valid = task("10시","10:00");
        AiPipeline.verifyDeadline(valid,memo,null,List.of());
        assertThat(valid.hasNonNull("dueAt")).isTrue();
        var minutes = task("오후 세 시 반","15:30");
        AiPipeline.verifyDeadline(minutes,"",null,List.of(Map.of("text","보고서 검토는 오후 세 시 반까지")));
        assertThat(minutes.hasNonNull("dueAt")).isTrue();
        System.out.println("AI mixed_time=10,15 invalid_draft_hour=null required_confirmation=TIME");
    }

    @Test
    void unicodeBoundariesApplyToDirectMemoSpeechCorrectionAndUtf8Attachments() {
        String full="가".repeat(11999)+"😀";
        assertThat(full.length()).isEqualTo(12001);
        assertThat(full.getBytes(StandardCharsets.UTF_8)).hasSize(36001);
        assertThatThrownBy(() -> new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,
                json.createObjectNode().put("text"," \n").put("externalConsent",true)).validate())
                .isInstanceOf(ApiFailure.class);
        for (String memo : List.of("가","가".repeat(11999),full,"가\n"+"가".repeat(11997),"가\n".repeat(4000))) {
            var source = json.createObjectNode().put("text", memo).put("externalConsent",true);
            new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,source).validate();
            assertThat(AiSources.attachmentText(memo.getBytes(StandardCharsets.UTF_8))).isEqualTo(memo);
            var input = json.createObjectNode().put("audio","mock");
            var speech = echo(memo).generateTracked("PERSONAL_AUDIO",input,List.of(),unused);
            assertThat(speech.get("transcriptText").asString()).isEqualTo(memo);
            input.put("correctedTranscript",memo);
            var corrected = echo("ignored").generateTracked("PERSONAL_AUDIO",input,List.of(),unused);
            assertThat(corrected.get("transcriptText").asString()).isEqualTo(memo);
        }
        var tooLong = json.createObjectNode().put("text",full+"A").put("externalConsent",true);
        assertThatThrownBy(() -> new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN,null,null,tooLong).validate())
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> AiValues.required(tooLong,"text",12000)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> AiSources.attachmentText((full+"A").getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> AiSources.attachmentText(new byte[]{(byte)0xff})).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> echo(full+"A").generateTracked("PERSONAL_AUDIO",
                json.createObjectNode().put("audio","mock"),List.of(),unused)).hasMessage("TRANSCRIPT_TOO_LONG");
        assertThatThrownBy(() -> echo(" ").generateTracked("PERSONAL_AUDIO",
                json.createObjectNode().put("audio","mock"),List.of(),unused)).hasMessage("EMPTY_TRANSCRIPT");
    }

    @Test
    void mediaLengthIncludesPrefixAndEncoding() {
        for (var field : List.of("audio","image","photo")) {
            var max = switch (field) {
                case "audio" -> 8_000_000;
                case "image" -> 6_000_000;
                default -> 4_000_000;
            };
            var kind = field.equals("audio") ? AiJobRequest.Kind.PERSONAL_AUDIO : AiJobRequest.Kind.INK_OR_SKETCH;
            var prefix = field.equals("audio") ? "data:audio/webm;base64," : "data:image/png;base64,";
            var request = json.createObjectNode().put("text","메모").put("externalConsent",true);
            for (int n : List.of(max-1,max,max+1)) {
                request.put(field,prefix+"A".repeat(n-prefix.length()));
                if (n <= max) assertThat(AiValues.field(request,field,max)).hasSize(n);
                else assertThatThrownBy(() -> AiValues.field(request,field,max)).isInstanceOf(ApiFailure.class);
            }
            int padded = (max-prefix.length())/4*4;
            request.put(field,prefix+"A".repeat(padded));
            new AiJobRequest(kind,null,null,request).validate();
            request.put(field,prefix+"A".repeat(padded+4));
            assertThatThrownBy(() -> new AiJobRequest(kind,null,null,request).validate()).isInstanceOf(ApiFailure.class);
        }
    }

    private AiPipeline echo(String transcript) {
        return new AiPipeline((kind, context, sources, meter) -> {
            var result=json.createObjectNode();
            result.putArray("items");
            return result;
        }, (audio,meter)->new AudioTranscriber.Transcript(transcript,null));
    }

    @Test
    void thirtyProposalsMaximum() {
        for (int size : List.of(29,30,31)) {
            var pipeline = new AiPipeline((kind,context,sources,meter)->{
                var response = json.createObjectNode();
                var items = response.putArray("items");
                for (int n=0; n<size; n++) items.addObject().put("resource","TASK").put("title","기록");
                return response;
            },(audio,meter) -> fail("audio"));
            if (size <= 30) assertThat(pipeline.generateTracked("PERSONAL_PLAN",json.createObjectNode(),List.of(),unused)
                    .path("items").size()).isEqualTo(size);
            else assertThatThrownBy(() -> pipeline.generateTracked("PERSONAL_PLAN",
                    json.createObjectNode(),List.of(),unused)).hasMessage("INVALID_RESULT");
        }
    }
}
