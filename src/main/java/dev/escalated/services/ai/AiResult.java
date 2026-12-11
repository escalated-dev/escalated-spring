package dev.escalated.services.ai;

/** What a provider returned for one completion. */
public record AiResult(String text, Integer inputTokens, Integer outputTokens, String model) {
}
