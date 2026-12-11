package dev.escalated.services.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;

/**
 * Anthropic's native Messages API ({@code https://api.anthropic.com}, version 2023-06-01). A base
 * URL with or without the trailing {@code /v1} both work.
 */
public class AnthropicDriver extends HttpAiDriver {

    public static final String VERSION = "2023-06-01";
    public static final String DEFAULT_BASE_URL = "https://api.anthropic.com";

    public AnthropicDriver(AiHttp http, IntSupplier timeoutSeconds, Map<String, Instant> noTemperature, Clock clock) {
        super(http, timeoutSeconds, noTemperature, clock);
    }

    @Override
    public AiResult complete(AiEndpoint endpoint, String system, String user, int maxTokens, double temperature) {
        String url = url(endpoint, "messages");
        boolean withTemperature = !temperatureUnsupported(endpoint);
        AiHttp.Response response = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", endpoint.model());
            body.put("max_tokens", maxTokens);
            body.put("system", system);
            body.put("messages", List.of(Map.of("role", "user", "content", user)));
            if (withTemperature) {
                body.put("temperature", temperature);
            }

            response = send(endpoint, "POST", url, body);

            if (response.successful()) {
                return result(json(response));
            }
            if (withTemperature && refusesTemperature(response)) {
                withTemperature = false;
                rememberTemperatureUnsupported(endpoint);
                continue;
            }
            throw failure(endpoint, response);
        }
        throw failure(endpoint, response);
    }

    @Override
    public List<String> models(AiEndpoint endpoint) {
        AiHttp.Response response = send(endpoint, "GET", url(endpoint, "models") + "?limit=1000", null);
        if (!response.successful()) {
            throw failure(endpoint, response);
        }
        JsonNode json = json(response);
        return json == null ? List.of() : modelIds(json.get("data"));
    }

    @Override
    Map<String, String> headers(AiEndpoint endpoint) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("anthropic-version", VERSION);
        if (endpoint.hasKey()) {
            headers.put("x-api-key", endpoint.apiKey());
        }
        return headers;
    }

    private static AiResult result(JsonNode json) {
        JsonNode root = json == null ? HttpAiDriver.JSON.createObjectNode() : json;
        // Thinking blocks and any other non-text blocks are skipped.
        StringBuilder text = new StringBuilder();
        for (JsonNode block : root.path("content")) {
            if (block.isObject() && "text".equals(text(block.path("type")))) {
                text.append(block.path("text").isTextual() ? block.path("text").asText() : "");
            }
        }
        String answer = text.toString().strip();
        if (answer.isEmpty()) {
            String stop = text(root.path("stop_reason"));
            if ("refusal".equals(stop)) {
                throw new AiProviderException("The model declined to answer this request.");
            }
            if ("max_tokens".equals(stop)) {
                throw new AiProviderException("The model used up the output token limit before answering."
                        + " Raise \"Max output tokens\" in AI assist settings.");
            }
            throw new AiProviderException("The provider returned an empty answer.");
        }
        return new AiResult(answer,
                integer(root.path("usage").path("input_tokens")),
                integer(root.path("usage").path("output_tokens")),
                text(root.path("model")));
    }

    private static String url(AiEndpoint endpoint, String path) {
        String base = trimSlashes(endpoint.baseUrl() == null || endpoint.baseUrl().isBlank()
                ? DEFAULT_BASE_URL : endpoint.baseUrl());
        return (base.endsWith("/v1") ? base : base + "/v1") + "/" + path;
    }
}
