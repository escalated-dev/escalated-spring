package dev.escalated.services.email;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.SettingsService;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The two switches for ticket email: {@code notify_agents_by_email} and
 * {@code notify_requesters_by_email} in the settings table (Admin > Settings > Email), with
 * {@code escalated.email.notify-agents-by-email} and
 * {@code escalated.email.notify-requesters-by-email} as the fallback. Both default to off, so an
 * install that upgrades sends no new email until someone switches it on.
 */
@Component
public class TicketMailSettings {

    public static final String NOTIFY_AGENTS = "notify_agents_by_email";
    public static final String NOTIFY_REQUESTERS = "notify_requesters_by_email";
    public static final String GROUP = "email";

    private static final Logger log = LoggerFactory.getLogger(TicketMailSettings.class);

    private final SettingsService settings;
    private final EscalatedProperties properties;

    public TicketMailSettings(SettingsService settings, EscalatedProperties properties) {
        this.settings = settings;
        this.properties = properties;
    }

    public boolean notifyAgents() {
        return resolve(NOTIFY_AGENTS, properties.getEmail().isNotifyAgentsByEmail());
    }

    public boolean notifyRequesters() {
        return resolve(NOTIFY_REQUESTERS, properties.getEmail().isNotifyRequestersByEmail());
    }

    /** Saves a switch, as {@code "1"} or {@code "0"}. */
    public void save(String key, boolean on) {
        settings.set(key, on ? "1" : "0", GROUP);
    }

    private boolean resolve(String key, boolean fallback) {
        Optional<String> saved;
        try {
            saved = settings.get(key);
        } catch (RuntimeException unreadable) {
            log.debug("Escalated could not read the {} setting; using the configured value: {}", key,
                    unreadable.getMessage());
            return fallback;
        }
        // A blank saved value is no choice at all: the configuration decides.
        Boolean parsed = saved.filter(value -> !value.isBlank()).map(TicketMailSettings::parse).orElse(null);
        return parsed == null ? fallback : parsed;
    }

    /** A stored or posted switch value, or null when it is neither on nor off. */
    public static Boolean parse(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value == null) {
            return null;
        }
        return switch (String.valueOf(value).trim().toLowerCase(Locale.ROOT)) {
            case "1", "true", "on", "yes" -> Boolean.TRUE;
            case "0", "false", "off", "no", "" -> Boolean.FALSE;
            default -> null;
        };
    }
}
