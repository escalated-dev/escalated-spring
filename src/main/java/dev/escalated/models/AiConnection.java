package dev.escalated.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.List;

/**
 * An AI assist provider connection (docs/ai-assist.md): a provider account and a model.
 *
 * <p>{@code api_key} holds the key sealed by {@code AiSecrets} (AES-256-GCM), never the key
 * itself, and is never serialised: admin pages learn only whether one is set.
 */
@Entity
@Table(name = "escalated_ai_connections")
public class AiConnection extends BaseEntity {

    public static final String DRIVER_OPENAI_COMPATIBLE = "openai_compatible";
    public static final String DRIVER_ANTHROPIC = "anthropic";
    public static final List<String> DRIVERS = List.of(DRIVER_OPENAI_COMPATIBLE, DRIVER_ANTHROPIC);

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, length = 32)
    private String driver;

    @Column(name = "base_url", nullable = false, length = 500)
    private String baseUrl;

    @JsonIgnore
    @Column(name = "api_key", columnDefinition = "TEXT")
    private String apiKey;

    @Column(nullable = false, length = 200)
    private String model;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDriver() {
        return driver;
    }

    public void setDriver(String driver) {
        this.driver = driver;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /** The sealed key, or null. */
    @JsonIgnore
    public String getApiKey() {
        return apiKey;
    }

    /** Takes the sealed key (see {@code AiSecrets}), or null for none. */
    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    @JsonIgnore
    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isEmpty();
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
