package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.AiMeter;
import com.oneul.shareroom.ai.application.AudioTranscriber;
import com.oneul.shareroom.ai.domain.AiValues;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import tools.jackson.databind.JsonNode;

import java.util.Base64;

@Component
public record OpenAiTranscriber(OpenAiClient api) implements AudioTranscriber {
    @Override
    public Transcript transcribe(String data, AiMeter meter) {
        if (!api.configured) throw new IllegalStateException("PROVIDER_UNCONFIGURED");
        var response = api.call(meter, "TRANSCRIPTION", api.speechModel, () -> send(data));
        return new Transcript(AiValues.field(response, "text", 12000), response.get("segments"));
    }

    private JsonNode send(String data) {
        int comma = data.indexOf(',');
        String mime = data.substring(5, data.indexOf(';'));
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("model", api.speechModel);
        if (api.speechModel.equals("whisper-1")) body.add("response_format", "verbose_json");
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(mime));
        headers.setContentDispositionFormData("file", "recording." + mime.substring(6));
        body.add(
                "file",
                new HttpEntity<>(
                        new ByteArrayResource(
                                Base64.getDecoder().decode(data.substring(comma + 1))),
                        headers));
        JsonNode response =
                api.client.post()
                        .uri("/audio/transcriptions")
                        .contentType(MediaType.MULTIPART_FORM_DATA)
                        .body(body)
                        .retrieve()
                        .body(JsonNode.class);
        return response;
    }
}
