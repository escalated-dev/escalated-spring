package dev.escalated.mcp;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.SettingsService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * The MCP server's admin settings (Admin, Settings, MCP server; docs/mcp.md), read from the settings
 * store with {@code escalated.mcp.*} as the fallback until an admin saves them. Every setting is
 * off-safe: when the settings table cannot be read, the configuration values apply.
 */
@Component
public class McpSettings {

    public static final String ENABLED = "mcp_enabled";
    public static final String ALLOW_CUSTOMER_REPLIES = "mcp_allow_customer_replies";
    public static final String ALLOW_TICKET_UPDATES = "mcp_allow_ticket_updates";
    public static final String GROUP = "mcp";

    /** {@code escalated_api_tokens.kind} of the tokens made on the connect page. */
    public static final String TOKEN_KIND = "mcp";
    /** Prefix of those tokens' names. */
    public static final String TOKEN_NAME_PREFIX = "MCP: ";
    /** The endpoint, relative to the context path. */
    public static final String PATH = "/escalated/api/v1/mcp";

    private final SettingsService settings;
    private final ObjectProvider<EscalatedProperties> properties;

    public McpSettings(SettingsService settings, ObjectProvider<EscalatedProperties> properties) {
        this.settings = settings;
        this.properties = properties;
    }

    public EscalatedProperties.McpProperties config() {
        return properties.getIfAvailable(EscalatedProperties::new).getMcp();
    }

    public boolean enabled() {
        return bool(ENABLED, config().isEnabled());
    }

    public boolean allowCustomerReplies() {
        return bool(ALLOW_CUSTOMER_REPLIES, config().isAllowCustomerReplies());
    }

    public boolean allowTicketUpdates() {
        return bool(ALLOW_TICKET_UPDATES, config().isAllowTicketUpdates());
    }

    /** The three settings, typed. */
    public Map<String, Object> all() {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put(ENABLED, enabled());
        all.put(ALLOW_CUSTOMER_REPLIES, allowCustomerReplies());
        all.put(ALLOW_TICKET_UPDATES, allowTicketUpdates());
        return all;
    }

    public void save(String key, boolean value) {
        settings.set(key, value ? "1" : "0", GROUP);
    }

    /** The URL an MCP client connects to: this server's own, as the current request reached it. */
    public String endpointUrl() {
        try {
            return ServletUriComponentsBuilder.fromCurrentContextPath().path(PATH).toUriString();
        } catch (IllegalStateException outsideARequest) {
            return PATH;
        }
    }

    private boolean bool(String key, boolean fallback) {
        Optional<String> stored;
        try {
            stored = settings.get(key);
        } catch (RuntimeException unreadable) {
            return fallback;
        }
        if (stored.isEmpty() || stored.get().isBlank()) {
            return fallback;
        }
        String value = stored.get().trim();
        return "1".equals(value) || "true".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value);
    }
}
