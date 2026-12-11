package dev.escalated.services.email;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedProperties.AgentRepliesProperties;
import dev.escalated.services.SettingsService;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Inbound email options an admin can change on the Settings page, as escalated-laravel's
 * {@code Support/InboundEmailSettings}. Each one reads the saved setting first and falls back to
 * {@code escalated.email.*}, so a host that never opens the Settings page keeps what its
 * configuration says.
 *
 * <pre>
 * Setting key                           Property (escalated.email.)              Default
 * agent_replies_enabled                 agent-replies.enabled                    false
 * agent_replies_require_authentication  agent-replies.require-authentication     true
 * agent_replies_allowed_domains         agent-replies.allowed-domains            (any domain)
 * agent_replies_notify_on_rejection     agent-replies.notify-on-rejection        true
 * agent_replies_trusted_authserv_ids    agent-replies.trusted-authserv-ids       (none trusted)
 * reopen_on_requester_reply             reopen-on-reply.requester                always
 * reopen_on_agent_reply                 reopen-on-reply.agent                    never
 * strip_quoted_requester_replies        strip-quoted-requester-replies           false
 * </pre>
 */
@Component
public class InboundEmailSettings {

    public static final String AGENT_REPLIES_ENABLED = "agent_replies_enabled";
    public static final String AGENT_REPLIES_REQUIRE_AUTHENTICATION = "agent_replies_require_authentication";
    public static final String AGENT_REPLIES_ALLOWED_DOMAINS = "agent_replies_allowed_domains";
    public static final String AGENT_REPLIES_NOTIFY_ON_REJECTION = "agent_replies_notify_on_rejection";
    public static final String AGENT_REPLIES_TRUSTED_AUTHSERV_IDS = "agent_replies_trusted_authserv_ids";
    public static final String REOPEN_ON_REQUESTER_REPLY = "reopen_on_requester_reply";
    public static final String REOPEN_ON_AGENT_REPLY = "reopen_on_agent_reply";
    public static final String STRIP_QUOTED_REQUESTER_REPLIES = "strip_quoted_requester_replies";

    /** Agent reply by email, which also needs {@code escalated.email.inbound-secret}. */
    public static final List<String> AGENT_REPLY_KEYS = List.of(
            AGENT_REPLIES_ENABLED, AGENT_REPLIES_REQUIRE_AUTHENTICATION, AGENT_REPLIES_ALLOWED_DOMAINS,
            AGENT_REPLIES_NOTIFY_ON_REJECTION, AGENT_REPLIES_TRUSTED_AUTHSERV_IDS);

    /** How any emailed reply is handled. */
    public static final List<String> REPLY_HANDLING_KEYS = List.of(
            REOPEN_ON_REQUESTER_REPLY, REOPEN_ON_AGENT_REPLY, STRIP_QUOTED_REQUESTER_REPLIES);

    /** The settings group these are saved under. */
    public static final String GROUP = "inbound_email";

    /** Which kind of emailed reply. */
    public enum ReplyKind {
        REQUESTER, AGENT
    }

    /** Reopen a resolved or closed ticket. */
    public static final String REOPEN_ALWAYS = "always";

    /** Reopen a resolved ticket; leave a closed one closed. */
    public static final String REOPEN_RESOLVED_ONLY = "resolved_only";

    /** Never change the status. */
    public static final String REOPEN_NEVER = "never";

    public static final List<String> REOPEN_MODES = List.of(REOPEN_ALWAYS, REOPEN_RESOLVED_ONLY, REOPEN_NEVER);

    private static final Logger log = LoggerFactory.getLogger(InboundEmailSettings.class);

    private final SettingsService settings;
    private final EscalatedProperties properties;

    @Autowired
    public InboundEmailSettings(SettingsService settings, EscalatedProperties properties) {
        this.settings = settings;
        this.properties = properties;
    }

    /** Reads configuration only, for code built without a settings store. */
    public static InboundEmailSettings fromProperties(EscalatedProperties properties) {
        return new InboundEmailSettings(null, properties);
    }

    private AgentRepliesProperties agentReplies() {
        AgentRepliesProperties configured = properties.getEmail().getAgentReplies();
        return configured == null ? new AgentRepliesProperties() : configured;
    }

    /** The inbound secret that signs reply addresses, or empty. */
    public String inboundSecret() {
        String secret = properties.getEmail().getInboundSecret();
        return secret == null ? "" : secret;
    }

    public boolean agentRepliesEnabled() {
        return bool(AGENT_REPLIES_ENABLED, agentReplies().isEnabled());
    }

    /** Agent replies are on and an inbound secret is set, so agent addresses can be issued and checked. */
    public boolean agentRepliesActive() {
        return !inboundSecret().isEmpty() && agentRepliesEnabled();
    }

    public boolean agentRepliesRequireAuthentication() {
        return bool(AGENT_REPLIES_REQUIRE_AUTHENTICATION, agentReplies().isRequireAuthentication());
    }

    public boolean agentRepliesNotifyOnRejection() {
        return bool(AGENT_REPLIES_NOTIFY_ON_REJECTION, agentReplies().isNotifyOnRejection());
    }

    /**
     * Sender domains allowed to post agent replies, lower-cased. Empty means any domain. Saved as
     * text separated by commas, spaces or new lines.
     */
    public List<String> agentRepliesAllowedDomains() {
        return saved(AGENT_REPLIES_ALLOWED_DOMAINS).map(InboundEmailSettings::parseList)
                .orElseGet(() -> parseList(agentReplies().getAllowedDomains()));
    }

    /**
     * {@code Authentication-Results} authserv-ids to trust, lower-cased: the names your own
     * receiving mail server writes. Empty means no header is trusted. SES verdicts do not need it.
     */
    public List<String> trustedAuthservIds() {
        return saved(AGENT_REPLIES_TRUSTED_AUTHSERV_IDS).map(InboundEmailSettings::parseList)
                .orElseGet(() -> parseList(agentReplies().getTrustedAuthservIds()));
    }

    /** How an emailed reply of this kind changes a resolved or closed ticket. */
    public String reopenOnReply(ReplyKind kind) {
        String fallback = kind == ReplyKind.REQUESTER ? REOPEN_ALWAYS : REOPEN_NEVER;
        EscalatedProperties.ReopenOnReplyProperties reopen = properties.getEmail().getReopenOnReply();
        String configured = reopen == null ? null
                : (kind == ReplyKind.REQUESTER ? reopen.getRequester() : reopen.getAgent());
        configured = isReopenMode(configured) ? configured.trim() : fallback;

        String key = kind == ReplyKind.REQUESTER ? REOPEN_ON_REQUESTER_REPLY : REOPEN_ON_AGENT_REPLY;
        return saved(key).filter(InboundEmailSettings::isReopenMode).map(String::trim).orElse(configured);
    }

    /**
     * Whether quoted history is cut from a requester's emailed reply. An agent's emailed reply is
     * always cut.
     */
    public boolean stripQuotedRequesterReplies() {
        return bool(STRIP_QUOTED_REQUESTER_REPLIES, properties.getEmail().isStripQuotedRequesterReplies());
    }

    /**
     * Whether notifications carry the "reply above this line" marker: only when something cuts
     * at it, so mail is unchanged for installs that use neither option.
     */
    public boolean replyMarkerEnabled() {
        return agentRepliesEnabled() || stripQuotedRequesterReplies();
    }

    /** Saves a value under its key, in this group. */
    public void save(String key, String value) {
        settings.set(key, value, GROUP);
    }

    public static boolean isReopenMode(String value) {
        return value != null && REOPEN_MODES.contains(value.trim());
    }

    /** A list given as text (commas, semicolons, spaces or new lines) or as a collection, cleaned. */
    public static List<String> parseList(Object value) {
        List<String> items = new ArrayList<>();
        if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                if (item != null) {
                    items.add(item.toString());
                }
            }
        } else if (value != null) {
            for (String item : value.toString().split("[\\s,;]+")) {
                items.add(item);
            }
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String item : items) {
            String trimmed = trimChars(item.toLowerCase(Locale.ROOT), " \t\n\r\u0000\u000B@.");
            if (!trimmed.isEmpty()) {
                cleaned.add(trimmed);
            }
        }
        return new ArrayList<>(cleaned);
    }

    private boolean bool(String key, boolean fallback) {
        Boolean parsed = saved(key).filter(value -> !value.isBlank()).map(TicketMailSettings::parse).orElse(null);
        return parsed == null ? fallback : parsed;
    }

    /** The saved value, or empty when nothing is saved (or the store cannot be read). */
    private Optional<String> saved(String key) {
        if (settings == null) {
            return Optional.empty();
        }
        try {
            return settings.get(key);
        } catch (RuntimeException unreadable) {
            log.debug("Escalated could not read the {} setting; using the configured value: {}", key,
                    unreadable.getMessage());
            return Optional.empty();
        }
    }

    private static String trimChars(String value, String chars) {
        int start = 0;
        int end = value.length();
        while (start < end && chars.indexOf(value.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(value.charAt(end - 1)) >= 0) {
            end--;
        }
        return value.substring(start, end);
    }
}
