package dev.escalated.services.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

/** The parts both drivers share: the HTTP call, timeouts and error text. */
abstract class HttpAiDriver implements AiDriver {

    static final ObjectMapper JSON = new ObjectMapper();

    /** How long a model that refused {@code temperature} is remembered as refusing it. */
    static final Duration TEMPERATURE_MEMORY = Duration.ofDays(1);

    private final AiHttp http;
    private final IntSupplier timeoutSeconds;
    private final Map<String, Instant> noTemperature;
    private final Clock clock;

    HttpAiDriver(AiHttp http, IntSupplier timeoutSeconds, Map<String, Instant> noTemperature, Clock clock) {
        this.http = http;
        this.timeoutSeconds = timeoutSeconds;
        this.noTemperature = noTemperature == null ? new ConcurrentHashMap<>() : noTemperature;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** Headers the driver sends on every request, including authentication. */
    abstract Map<String, String> headers(AiEndpoint endpoint);

    int timeout() {
        return Math.max(1, timeoutSeconds.getAsInt());
    }

    /** Sends one request. A connection failure or timeout is an {@link AiProviderException}. */
    AiHttp.Response send(AiEndpoint endpoint, String method, String url, Map<String, Object> body) {
        String json = null;
        if (body != null) {
            try {
                json = JSON.writeValueAsString(body);
            } catch (JsonProcessingException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new AiProviderException("The base URL is not a valid URL.");
        }
        try {
            return http.send(new AiHttp.Request(method, uri, headers(endpoint), json, Duration.ofSeconds(timeout())));
        } catch (HttpTimeoutException timedOut) {
            throw new AiProviderException("The provider did not answer within " + timeout() + " seconds.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AiProviderException("The request to the provider was interrupted.");
        } catch (IOException | IllegalArgumentException failed) {
            String reason = failed.getMessage() == null || failed.getMessage().isBlank()
                    ? failed.getClass().getSimpleName() : failed.getMessage();
            if (reason.toLowerCase(Locale.ROOT).contains("timed out")) {
                throw new AiProviderException("The provider did not answer within " + timeout() + " seconds.");
            }
            throw new AiProviderException(clean(endpoint, "Could not connect to the provider: " + reason));
        }
    }

    /** The answer as JSON, or null when it is not JSON. */
    static JsonNode json(AiHttp.Response response) {
        if (response.body() == null || response.body().isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(response.body());
        } catch (IOException notJson) {
            return null;
        }
    }

    /** The provider's own error text, or a plain description of the status. */
    String errorMessage(AiEndpoint endpoint, AiHttp.Response response) {
        JsonNode json = json(response);
        if (json != null) {
            JsonNode first = json.isArray() && json.size() > 0 && json.get(0).isObject() ? json.get(0) : json;
            List<JsonNode> candidates = List.of(
                    first.path("error").path("message"),
                    first.path("error"),
                    first.path("message"),
                    first.path("detail"),
                    first.path("detail").path(0).path("msg"));
            for (JsonNode candidate : candidates) {
                if (candidate.isTextual() && !candidate.asText().isBlank()) {
                    return clean(endpoint, "The provider answered " + response.status() + ": " + candidate.asText().trim());
                }
            }
        }
        return switch (response.status()) {
            case 401, 403 -> "The provider refused the API key (" + response.status() + ").";
            case 404 -> "The provider answered 404. Check the base URL and the model name.";
            case 429 -> "The provider is rate limiting this key (429). Try again shortly.";
            default -> "The provider answered " + response.status() + ".";
        };
    }

    AiProviderException failure(AiEndpoint endpoint, AiHttp.Response response) {
        return new AiProviderException(errorMessage(endpoint, response), response.status());
    }

    /** Shortens provider text and makes sure the key can never be echoed back. */
    static String clean(AiEndpoint endpoint, String message) {
        String text = message;
        if (endpoint.hasKey()) {
            text = text.replace(endpoint.apiKey(), "[api key]");
        }
        text = text.replaceAll("\\s+", " ");
        if (text.codePointCount(0, text.length()) > 300) {
            text = text.substring(0, text.offsetByCodePoints(0, 300)).stripTrailing() + "...";
        }
        return text;
    }

    /**
     * Some models refuse a {@code temperature} (reasoning models, the newest Claude models). After
     * one refusal the connection's model is remembered for a day, so later requests leave it out
     * instead of failing first.
     */
    boolean temperatureUnsupported(AiEndpoint endpoint) {
        Instant until = noTemperature.get(temperatureKey(endpoint));
        if (until == null) {
            return false;
        }
        if (clock.instant().isAfter(until)) {
            noTemperature.remove(temperatureKey(endpoint));
            return false;
        }
        return true;
    }

    void rememberTemperatureUnsupported(AiEndpoint endpoint) {
        noTemperature.put(temperatureKey(endpoint), clock.instant().plus(TEMPERATURE_MEMORY));
    }

    static boolean refusesTemperature(AiHttp.Response response) {
        return response.status() == 400 && response.body() != null
                && response.body().toLowerCase(Locale.ROOT).contains("temperature");
    }

    private static String temperatureKey(AiEndpoint endpoint) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(
                    (endpoint.driver() + "|" + endpoint.baseUrl() + "|" + endpoint.model()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** The {@code id} of each model object, unique, in natural order ignoring case. */
    static List<String> modelIds(JsonNode data) {
        Set<String> ids = new LinkedHashSet<>();
        if (data != null && data.isArray()) {
            for (JsonNode model : data) {
                JsonNode id = model.path("id");
                if (model.isObject() && id.isTextual() && !id.asText().isEmpty()) {
                    ids.add(id.asText());
                }
            }
        }
        List<String> sorted = new ArrayList<>(ids);
        sorted.sort(HttpAiDriver::naturalCompare);
        return sorted;
    }

    /** Case-insensitive, with runs of digits compared as numbers ({@code gpt-9} before {@code gpt-10}). */
    static int naturalCompare(String left, String right) {
        String a = left.toLowerCase(Locale.ROOT);
        String b = right.toLowerCase(Locale.ROOT);
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            char x = a.charAt(i);
            char y = b.charAt(j);
            if (Character.isDigit(x) && Character.isDigit(y)) {
                int startI = i;
                int startJ = j;
                while (i < a.length() && Character.isDigit(a.charAt(i))) {
                    i++;
                }
                while (j < b.length() && Character.isDigit(b.charAt(j))) {
                    j++;
                }
                String numberA = a.substring(startI, i).replaceFirst("^0+(?=.)", "");
                String numberB = b.substring(startJ, j).replaceFirst("^0+(?=.)", "");
                if (numberA.length() != numberB.length()) {
                    return numberA.length() - numberB.length();
                }
                int compared = numberA.compareTo(numberB);
                if (compared != 0) {
                    return compared;
                }
            } else {
                if (x != y) {
                    return x - y;
                }
                i++;
                j++;
            }
        }
        int byLength = (a.length() - i) - (b.length() - j);
        return byLength != 0 ? byLength : left.compareTo(right);
    }

    static Integer integer(JsonNode node) {
        return node != null && node.isNumber() ? node.asInt() : null;
    }

    static String text(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    /** The host of a URL, lower-cased, or "". */
    static String host(String url) {
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }

    static String trimSlashes(String url) {
        String trimmed = url == null ? "" : url;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
