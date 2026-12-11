package dev.escalated.services.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The OpenAI Chat Completions wire format at any base URL: OpenAI, OpenRouter, Gemini's OpenAI
 * endpoint, Mistral, Groq, DeepSeek, xAI, Azure OpenAI, and local servers (Ollama, LM Studio) that
 * need no key.
 */
public class OpenAiCompatibleDriver extends HttpAiDriver {

    private final Supplier<String> appUrl;
    private final Supplier<String> appName;

    public OpenAiCompatibleDriver(AiHttp http, IntSupplier timeoutSeconds, Map<String, Instant> noTemperature,
                                  Clock clock, Supplier<String> appUrl, Supplier<String> appName) {
        super(http, timeoutSeconds, noTemperature, clock);
        this.appUrl = appUrl;
        this.appName = appName;
    }

    @Override
    public AiResult complete(AiEndpoint endpoint, String system, String user, int maxTokens, double temperature) {
        String url = url(endpoint, "chat/completions");
        String tokensParameter = isOpenAi(endpoint) ? "max_completion_tokens" : "max_tokens";
        boolean withTemperature = !temperatureUnsupported(endpoint);
        boolean swappedTokens = false;
        AiHttp.Response response = null;

        // At most one retry for each parameter a model may refuse.
        for (int attempt = 0; attempt < 3; attempt++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", endpoint.model());
            body.put("messages", List.of(
                    Map.of("role", "system", "content", system),
                    Map.of("role", "user", "content", user)));
            body.put(tokensParameter, maxTokens);
            if (withTemperature) {
                body.put("temperature", temperature);
            }

            response = send(endpoint, "POST", url, body);

            if (response.successful()) {
                return result(endpoint, json(response));
            }
            if (withTemperature && refusesTemperature(response)) {
                withTemperature = false;
                rememberTemperatureUnsupported(endpoint);
                continue;
            }
            if (!swappedTokens && response.status() == 400 && response.body() != null
                    && response.body().contains("max_completion_tokens")) {
                tokensParameter = "max_tokens".equals(tokensParameter) ? "max_completion_tokens" : "max_tokens";
                swappedTokens = true;
                continue;
            }
            throw failure(endpoint, response);
        }
        throw failure(endpoint, response);
    }

    @Override
    public List<String> models(AiEndpoint endpoint) {
        AiHttp.Response response = send(endpoint, "GET", url(endpoint, "models"), null);
        if (!response.successful()) {
            throw failure(endpoint, response);
        }
        JsonNode json = json(response);
        if (json == null) {
            return List.of();
        }
        return modelIds(json.has("data") && !json.get("data").isNull() ? json.get("data") : json.get("models"));
    }

    @Override
    Map<String, String> headers(AiEndpoint endpoint) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (endpoint.hasKey()) {
            headers.put("Authorization", "Bearer " + endpoint.apiKey());
            // Azure OpenAI authenticates with api-key instead.
            if (host(endpoint.baseUrl()).contains(".openai.azure.com")) {
                headers.put("api-key", endpoint.apiKey());
            }
        }
        // OpenRouter attributes requests to the app that sends them.
        if ("openrouter.ai".equals(host(endpoint.baseUrl()))) {
            String url = appUrl.get();
            if (url != null && !url.isBlank()) {
                headers.put("HTTP-Referer", url);
            }
            String name = appName.get();
            headers.put("X-Title", name == null || name.isBlank() ? "Escalated" : name);
        }
        return headers;
    }

    private AiResult result(AiEndpoint endpoint, JsonNode json) {
        JsonNode root = json == null ? HttpAiDriver.JSON.createObjectNode() : json;
        JsonNode message = root.path("choices").path(0).path("message");
        JsonNode content = message.path("content");
        StringBuilder text = new StringBuilder();
        if (content.isArray()) {
            for (JsonNode part : content) {
                if (part.isObject()) {
                    text.append(part.path("text").isTextual() ? part.path("text").asText() : "");
                } else if (part.isTextual()) {
                    text.append(part.asText());
                }
            }
        } else if (content.isTextual()) {
            text.append(content.asText());
        }
        String answer = text.toString().strip();
        if (answer.isEmpty()) {
            String refusal = text(message.path("refusal"));
            if (refusal != null && !refusal.isEmpty()) {
                throw new AiProviderException(clean(endpoint, "The model declined: " + refusal));
            }
            if ("length".equals(text(root.path("choices").path(0).path("finish_reason")))) {
                throw new AiProviderException("The model used up the output token limit before answering."
                        + " Raise \"Max output tokens\" in AI assist settings.");
            }
            throw new AiProviderException("The provider returned an empty answer.");
        }
        return new AiResult(answer,
                integer(root.path("usage").path("prompt_tokens")),
                integer(root.path("usage").path("completion_tokens")),
                text(root.path("model")));
    }

    private static String url(AiEndpoint endpoint, String path) {
        return trimSlashes(endpoint.baseUrl()) + "/" + path;
    }

    private static boolean isOpenAi(AiEndpoint endpoint) {
        return "api.openai.com".equals(host(endpoint.baseUrl()));
    }
}
