package dev.escalated.services.ai;

/**
 * Where one request goes: a connection's driver, base URL, model and its API key in plain text
 * (null for none). Built for the call and never stored or serialised.
 */
public record AiEndpoint(String driver, String baseUrl, String apiKey, String model) {

    public boolean hasKey() {
        return apiKey != null && !apiKey.isEmpty();
    }

    @Override
    public String toString() {
        return "AiEndpoint[" + driver + " " + baseUrl + " " + model + "]";
    }
}
