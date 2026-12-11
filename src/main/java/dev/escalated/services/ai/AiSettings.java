package dev.escalated.services.ai;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AiConnection;
import dev.escalated.repositories.AiConnectionRepository;
import dev.escalated.services.SettingsService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * AI assist settings (docs/ai-assist.md): what an admin saved on Admin, Settings, AI assist, with
 * {@code escalated.ai.*} as the fallback for anything never saved. Values are stored as strings in
 * the settings table, group {@code ai}; booleans as "1"/"0", no connection as "".
 */
@Service
public class AiSettings {

    public static final String GROUP = "ai";

    /** The settings, in the order of escalated-laravel's {@code AiSettings::KEYS}. */
    public static final List<String> KEYS = List.of(
            "ai_enabled",
            "ai_default_connection_id",
            "ai_feature_suggest_reply",
            "ai_feature_summarize",
            "ai_feature_rewrite",
            "ai_instructions",
            "ai_include_internal_notes",
            "ai_include_customer_email",
            "ai_knowledge_base",
            "ai_max_output_tokens",
            "ai_temperature",
            "ai_requests_per_minute",
            "ai_log_content");

    public static final List<String> BOOLEANS = List.of(
            "ai_enabled",
            "ai_feature_suggest_reply",
            "ai_feature_summarize",
            "ai_feature_rewrite",
            "ai_include_internal_notes",
            "ai_include_customer_email",
            "ai_knowledge_base",
            "ai_log_content");

    public static final Map<String, String> FEATURES = Map.of(
            "suggest_reply", "ai_feature_suggest_reply",
            "summarize", "ai_feature_summarize",
            "rewrite", "ai_feature_rewrite");

    private final SettingsService settings;
    private final ObjectProvider<EscalatedProperties> properties;
    private final AiConnectionRepository connections;

    public AiSettings(SettingsService settings, ObjectProvider<EscalatedProperties> properties,
                      AiConnectionRepository connections) {
        this.settings = settings;
        this.properties = properties;
        this.connections = connections;
    }

    EscalatedProperties.AiProperties config() {
        return properties.getIfAvailable(EscalatedProperties::new).getAi();
    }

    /** Every setting, typed: booleans, ints, a double, a string and the connection id or null. */
    public Map<String, Object> all() {
        Map<String, Object> all = new LinkedHashMap<>();
        for (String key : KEYS) {
            all.put(key, get(key));
        }
        return all;
    }

    /** One setting, typed. */
    public Object get(String key) {
        Optional<String> stored = settings.get(key);
        EscalatedProperties.AiProperties config = config();
        return switch (key) {
            case "ai_enabled" -> bool(stored, config.isEnabled());
            case "ai_default_connection_id" -> stored.isPresent()
                    ? parseLong(stored.get()) : config.getDefaultConnectionId();
            case "ai_feature_suggest_reply" -> bool(stored, config.isFeatureSuggestReply());
            case "ai_feature_summarize" -> bool(stored, config.isFeatureSummarize());
            case "ai_feature_rewrite" -> bool(stored, config.isFeatureRewrite());
            case "ai_instructions" -> stored.orElse(config.getInstructions() == null ? "" : config.getInstructions());
            case "ai_include_internal_notes" -> bool(stored, config.isIncludeInternalNotes());
            case "ai_include_customer_email" -> bool(stored, config.isIncludeCustomerEmail());
            case "ai_knowledge_base" -> bool(stored, config.isKnowledgeBase());
            case "ai_max_output_tokens" -> integer(stored, config.getMaxOutputTokens());
            case "ai_temperature" -> decimal(stored, config.getTemperature());
            case "ai_requests_per_minute" -> integer(stored, config.getRequestsPerMinute());
            case "ai_log_content" -> bool(stored, config.isLogContent());
            default -> throw new IllegalArgumentException("Unknown AI assist setting " + key);
        };
    }

    public boolean bool(String key) {
        return Boolean.TRUE.equals(get(key));
    }

    public int integer(String key) {
        return ((Number) get(key)).intValue();
    }

    public double decimal(String key) {
        return ((Number) get(key)).doubleValue();
    }

    public String string(String key) {
        Object value = get(key);
        return value == null ? "" : value.toString();
    }

    /** Saves typed values: booleans as "1"/"0", null as "". Unknown keys are ignored. */
    public void save(Map<String, Object> values) {
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!KEYS.contains(entry.getKey())) {
                continue;
            }
            Object value = entry.getValue();
            String stored;
            if (value == null) {
                stored = "";
            } else if (value instanceof Boolean flag) {
                stored = flag ? "1" : "0";
            } else {
                stored = value.toString();
            }
            settings.set(entry.getKey(), stored, GROUP);
        }
    }

    public int timeoutSeconds() {
        return Math.max(1, config().getTimeout());
    }

    public int maxContextCharacters() {
        return config().getMaxContextCharacters();
    }

    /**
     * The connection AI assist uses: the default one when an admin chose it (only while active, an
     * inactive default is not swapped for another), otherwise the oldest active connection.
     */
    public Optional<AiConnection> connection() {
        Object chosen = get("ai_default_connection_id");
        if (chosen instanceof Long id) {
            return connections.findByIdAndActiveTrue(id);
        }
        return connections.findFirstByActiveTrueOrderByIdAsc();
    }

    /** On, with a connection to use. */
    public boolean enabled() {
        return bool("ai_enabled") && connection().isPresent();
    }

    /** {@link #enabled()} and the feature (suggest_reply, summarize, rewrite) is on. */
    public boolean featureEnabled(String feature) {
        String key = FEATURES.get(feature);
        return key != null && enabled() && bool(key);
    }

    /** The {@code ai} prop of the agent ticket page, or null when AI assist is off. */
    public Map<String, Object> agentProps() {
        if (!enabled()) {
            return null;
        }
        Map<String, Object> features = new LinkedHashMap<>();
        for (String feature : List.of("suggest_reply", "summarize", "rewrite")) {
            features.put(feature, bool(FEATURES.get(feature)));
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("enabled", true);
        props.put("features", features);
        return props;
    }

    private static boolean bool(Optional<String> stored, boolean fallback) {
        if (stored.isEmpty()) {
            return fallback;
        }
        String value = stored.get().trim();
        return "1".equals(value) || "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value);
    }

    private static int integer(Optional<String> stored, int fallback) {
        if (stored.isEmpty() || stored.get().isBlank()) {
            return fallback;
        }
        try {
            return (int) Math.round(Double.parseDouble(stored.get().trim()));
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static double decimal(Optional<String> stored, double fallback) {
        if (stored.isEmpty() || stored.get().isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(stored.get().trim());
        } catch (NumberFormatException invalid) {
            return fallback;
        }
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }
}
