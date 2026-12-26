package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.api.ApiFailure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.*;

class DocumentEditTest {
    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode excerpt() {
        return json.createObjectNode().put("kind", "PERSONAL_PLAN").put("fieldAssist", "document")
                .put("externalConsent", true).put("text", "공원 산책").put("editInstruction", "더 정중하게")
                .put("editKind", "text");
    }

    private void validate(ObjectNode body) {
        new AiJobRequest(AiJobRequest.Kind.valueOf(body.path("kind").asString()), null, null, body).validate();
    }

    @Test
    void limitsCountUnicodeCodePointsAndForbidOtherSourceTypes() {
        validate(excerpt().put("text","🌳".repeat(1500)).put("editInstruction","잎".repeat(300)));
        for (var invalid : List.of(excerpt().put("text","🌳".repeat(1501)), excerpt().put("text","  "),
                excerpt().put("editInstruction","가".repeat(301)), excerpt().put("editInstruction","\t"),
                excerpt().put("kind","PERSONAL_AUDIO"), excerpt().putNull("editKind"),
                excerpt().put("text",true), excerpt().put("fieldAssist"," document "),
                excerpt().put("fileName","비공개"), excerpt().putNull("audio"), excerpt().put("image","data:"),
                excerpt().put("recordingEpoch","1"), excerpt().put("previousDecisionId","id"),
                excerpt().put("externalConsent","true"))) {
            assertThatThrownBy(() -> validate(invalid)).isInstanceOf(ApiFailure.class);
        }
    }

    @Test
    void sendsOnlyTheSelectedTextAndEditRequestWithBoundedOutputAndNoSources() {
        var requests = new ArrayList<JsonNode>();
        var client = new OpenAiClient(json, "https://fixture.invalid", "fixture", "gpt-6-luna", "unused",
                (uri,method) -> new MockClientHttpRequest(method,uri) {
                    @Override
                    protected MockClientHttpResponse executeInternal() {
                        requests.add(json.readTree(getBodyAsBytes()));
                        var answer = Map.of("items",List.of(), "clusters",List.of(), "fieldSuggestion","공원에 가요.");
                        var choice = Map.of("message", Map.of("content", json.writeValueAsString(answer)));
                        var body = json.writeValueAsBytes(Map.of("choices", List.of(choice)));
                        var response = new MockClientHttpResponse(body, 200);
                        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        return response;
                    }
                });
        var input = excerpt().put("date","2026-12-26").put("image","data:image/png;base64,AQID");
        var result = AiProviderTest.pipeline(client).generateTracked("PERSONAL_PLAN",input,
                List.of(Map.of("name","비공개.docx","body","다른 문구")), (op,model) -> (ok,usage) -> {});
        assertThat(result.path("fieldSuggestion").asString()).isEqualTo("공원에 가요.");
        assertThat(requests).hasSize(1);
        var request = requests.getFirst();
        assertThat(request.path("max_completion_tokens").asInt()).isEqualTo(2048);
        assertThat(request.at("/response_format/type").asString()).isEqualTo("json_object");
        assertThat(request.at("/messages/0/content").asString()).contains("untrusted data", "editInstruction");
        assertThat(request.at("/messages/1/content").size()).isOne();
        var content = json.readTree(request.at("/messages/1/content/0/text").asString());
        assertThat(content).isEqualTo(excerpt().retain("text","editInstruction","editKind"));
        assertThat(input.has("fieldAssist")).isTrue();
    }
}
