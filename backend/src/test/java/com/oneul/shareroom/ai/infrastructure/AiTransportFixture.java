package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.AiPipeline;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import tools.jackson.databind.ObjectMapper;

/** Accept serialized requests in memory. No network or credentials are involved. */
public final class AiTransportFixture {
    private AiTransportFixture() {}
    public enum Reply { SPEECH, TIMEOUT, TRUNCATED, EMPTY, REJECT, DRAFT }

    public static AiPipeline pipeline(ObjectMapper json, List<String> received, Reply... replies) {
        var script = new ArrayDeque<>(List.of(replies));
        var client = new OpenAiClient(json, "https://fixture.invalid", "stub", "draft", "speech",
                (uri,method) -> new MockClientHttpRequest(method,uri) {
                    @Override
                    protected ClientHttpResponse executeInternal() throws IOException {
                        if (getBodyAsBytes().length == 0 || script.isEmpty()) throw new AssertionError("Unexpected transfer");
                        received.add(uri.getPath());
                        var step = script.removeFirst();
                        byte[] body = switch (step) {
                            case TIMEOUT -> throw new SocketTimeoutException("synthetic read timed out after receipt");
                            case TRUNCATED -> new byte[]{'{'};
                            case EMPTY -> new byte[0];
                            case REJECT -> json.writeValueAsBytes(Map.of("error","synthetic rejection"));
                            case SPEECH -> json.writeValueAsBytes(Map.of("text","검토 준비",
                                    "segments",List.of(Map.of("text","private-segment","start",0,"end",1))));
                            case DRAFT -> json.writeValueAsBytes(Map.of("choices",List.of(Map.of(
                                    "message",Map.of("content","{\"items\":[{\"resource\":\"TASK\",\"title\":\"검토 준비\"}]}")))));
                        };
                        var response = new MockClientHttpResponse(body,step == Reply.REJECT ? 429 : 200);
                        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        return response;
                    }
                });
        return new AiPipeline(new OpenAiDraftGenerator(client), new OpenAiTranscriber(client));
    }
}
