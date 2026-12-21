package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.AiMeter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Set;

@Component
public class OpenAiClient {
    final RestClient client;
    final ObjectMapper json;
    final String model, speechModel;
    final boolean configured;

    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiClient(
            ObjectMapper json,
            @Value("${shareroom.ai.base-url:https://api.openai.com/v1}") String url,
            @Value("${shareroom.ai.api-key:}") String key,
            @Value("${shareroom.ai.model:gpt-6-luna}") String model,
            @Value("${shareroom.ai.speech-model:gpt-transcribe}") String speechModel,
            @Value("${shareroom.ai.api-key-file:}") String file) {
        this(json, url, AiSecret.load(file, key), model, speechModel);
    }

    public OpenAiClient(ObjectMapper json, String url, String key, String model, String speechModel) {
        this(json, url, key, model, speechModel, httpTransport());
    }

    private static org.springframework.http.client.ClientHttpRequestFactory httpTransport() {
        var http = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        http.setConnectTimeout(5000);
        http.setReadTimeout(55000);
        return http;
    }

    OpenAiClient(ObjectMapper json, String url, String key, String model, String speechModel,
            org.springframework.http.client.ClientHttpRequestFactory http) {
        this.json = json;
        this.model = model;
        this.speechModel = speechModel;
        this.configured = !key.isBlank();
        var uri = URI.create(url);
        if (!"https".equals(uri.getScheme())
                && !Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost()))
            throw new IllegalArgumentException("AI endpoint requires HTTPS");
        client =
                RestClient.builder()
                        .requestFactory(http)
                        .baseUrl(url)
                        .defaultStatusHandler(status -> status.value() == 401 || status.value() == 403,
                                (request, response) -> { throw new IllegalStateException("PROVIDER_UNCONFIGURED"); })
                        .defaultHeader("Authorization", "Bearer " + key)
                        .build();
    }

    private static Long tokens(JsonNode usage, String primary, String alternate) {
        var value = usage.path(usage.hasNonNull(primary) ? primary : alternate);
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0 ? value.asLong() : null;
    }

    JsonNode call(AiMeter meter, String operation, String model, java.util.function.Supplier<JsonNode> send) {
        var complete = meter.begin(operation, model);
        JsonNode response;
        try {
            response = send.get();
        } catch (RuntimeException failure) {
            // Only an explicit HTTP error establishes a failed HTTP response.
            // I/O, timeout or decoding errors can follow provider acceptance.
            if (failure instanceof RestClientException && !(failure instanceof RestClientResponseException))
                throw new AiMeter.UnknownTransfer();
            complete.accept(false, new AiMeter.Usage(null, null, null));
            throw failure;
        }
        if (response == null || response.isNull()) throw new AiMeter.UnknownTransfer();
        var usage = response.path("usage");
        var duration = usage.path("seconds");
        Double seconds = duration.isNumber() && Double.isFinite(duration.asDouble()) && duration.asDouble() >= 0
                ? duration.asDouble() : null;
        complete.accept(true, new AiMeter.Usage(tokens(usage, "prompt_tokens", "input_tokens"),
                tokens(usage, "completion_tokens", "output_tokens"), seconds));
        return response;
    }

}
