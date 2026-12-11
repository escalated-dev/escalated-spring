package dev.escalated.services.email;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure helpers for RFC 5322 Message-ID threading and signed Reply-To
 * addresses. Mirrors the NestJS reference
 * <c>escalated-nestjs/src/services/email/message-id.ts</c>.
 *
 * <p>Message-ID format:
 * <ul>
 *   <li><code>&lt;ticket-{ticketId}@{domain}&gt;</code> — initial ticket email</li>
 *   <li><code>&lt;ticket-{ticketId}-reply-{replyId}@{domain}&gt;</code> — agent reply</li>
 * </ul>
 *
 * <p>Signed Reply-To format:
 * <code>reply+{ticketId}.{hmac8}@{domain}</code>
 *
 * <p>The signed Reply-To carries identity even when clients strip our
 * Message-ID / In-Reply-To headers — inbound provider webhook verifies
 * the signature before routing the reply to the ticket.
 *
 * <p>Agent Reply-To format (agent reply by email, see docs/agent-email-replies.md):
 * <code>reply+{ticketId}.a{userId}.{mac16}@{domain}</code>
 *
 * <p>Given only to a staff member's notifications. It names the ticket and the
 * recipient, and the MAC (the first 16 hex characters of HMAC-SHA256 over
 * <code>"{ticketId}|{userId}|agent"</code>) binds the two, so it cannot be edited to
 * point at another ticket or another person. The requester format above is unchanged.
 */
public final class MessageIdUtil {

    private static final Pattern TICKET_ID_IN_MSG = Pattern.compile("ticket-(\\d+)(?:-reply-\\d+)?@", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLY_LOCAL_PART = Pattern.compile("^reply\\+(\\d+)\\.([a-f0-9]{8})$", Pattern.CASE_INSENSITIVE);

    /**
     * Hex characters of HMAC-SHA256 kept in an agent Reply-To (64 bits). Long enough that
     * guessing one is not practical, short enough that the local part stays under the
     * 64-character limit for most ids.
     */
    public static final int AGENT_MAC_LENGTH = 16;

    /**
     * User ids that may appear in an agent Reply-To. Anything else would not be a valid email
     * local part, so such a user keeps the requester format instead.
     */
    private static final String AGENT_USER_ID = "[A-Za-z0-9-]{1,64}";
    private static final Pattern AGENT_USER_ID_PATTERN = Pattern.compile("^" + AGENT_USER_ID + "$");
    private static final Pattern AGENT_LOCAL_PART = Pattern.compile(
            "^reply\\+(\\d+)\\.a(" + AGENT_USER_ID + ")\\.([a-f0-9]{" + AGENT_MAC_LENGTH + "})$",
            Pattern.CASE_INSENSITIVE);

    /** The ticket and the staff member an agent Reply-To names. The user id keeps its spelling. */
    public record AgentReplyTarget(long ticketId, String userId) {
    }

    private MessageIdUtil() {
        // static helpers only
    }

    /**
     * Build an RFC 5322 Message-ID. Pass {@code null} for {@code replyId}
     * on the initial ticket email; the tail "-reply-{id}" is appended
     * only when {@code replyId} is non-null.
     */
    public static String buildMessageId(long ticketId, Long replyId, String domain) {
        String body = replyId != null ? "ticket-" + ticketId + "-reply-" + replyId : "ticket-" + ticketId;
        return "<" + body + "@" + domain + ">";
    }

    /**
     * Extract the ticket id from a Message-ID we issued. Accepts the
     * header value with or without angle brackets. Returns
     * {@link Optional#empty()} when the input doesn't match our shape.
     */
    public static Optional<Long> parseTicketIdFromMessageId(String raw) {
        if (raw == null) return Optional.empty();
        Matcher m = TICKET_ID_IN_MSG.matcher(raw);
        if (!m.find()) return Optional.empty();
        try {
            return Optional.of(Long.parseLong(m.group(1)));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    /**
     * Build a signed Reply-To address. The 8-character HMAC-SHA256
     * signature over the ticket id + secret prevents tampering.
     */
    public static String buildReplyTo(long ticketId, String secret, String domain) {
        return "reply+" + ticketId + "." + sign(ticketId, secret) + "@" + domain;
    }

    /**
     * Verify a full reply-to address (local@domain) or just the local
     * part. Returns the ticket id on success.
     */
    public static Optional<Long> verifyReplyTo(String address, String secret) {
        if (address == null) return Optional.empty();
        int at = address.indexOf('@');
        String local = at > 0 ? address.substring(0, at) : address;
        Matcher m = REPLY_LOCAL_PART.matcher(local);
        if (!m.matches()) return Optional.empty();
        long ticketId;
        try {
            ticketId = Long.parseLong(m.group(1));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
        String expected = sign(ticketId, secret);
        if (!expected.equalsIgnoreCase(m.group(2))) {
            return Optional.empty();
        }
        return Optional.of(ticketId);
    }

    /**
     * Build an agent Reply-To, {@code reply+{ticketId}.a{userId}.{mac16}@{domain}}, or null when
     * the user id cannot be written into an address.
     */
    public static String buildAgentReplyTo(long ticketId, String userId, String secret, String domain) {
        if (userId == null || !AGENT_USER_ID_PATTERN.matcher(userId).matches()) {
            return null;
        }
        return "reply+" + ticketId + ".a" + userId + "." + signAgent(ticketId, userId, secret) + "@" + domain;
    }

    /**
     * Whether an address has the agent Reply-To shape. Says nothing about whether its MAC is
     * valid: use {@link #verifyAgentReplyTo} for that.
     */
    public static boolean isAgentReplyTo(String address) {
        return parseAgentReplyTo(address) != null;
    }

    /**
     * Verify an agent Reply-To (full address or local part). Returns the ticket and the user it
     * names when the MAC matches (compared in constant time, ignoring case), empty otherwise.
     */
    public static Optional<AgentReplyTarget> verifyAgentReplyTo(String address, String secret) {
        if (secret == null || secret.isEmpty()) {
            return Optional.empty();
        }
        Matcher m = parseAgentReplyTo(address);
        if (m == null) {
            return Optional.empty();
        }
        long ticketId;
        try {
            ticketId = Long.parseLong(m.group(1));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
        String userId = m.group(2);
        byte[] expected = signAgent(ticketId, userId, secret).getBytes(StandardCharsets.US_ASCII);
        byte[] given = m.group(3).toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, given)
                ? Optional.of(new AgentReplyTarget(ticketId, userId))
                : Optional.empty();
    }

    private static Matcher parseAgentReplyTo(String address) {
        if (address == null || address.isEmpty()) {
            return null;
        }
        int at = address.lastIndexOf('@');
        String local = at >= 0 ? address.substring(0, at) : address;
        Matcher m = AGENT_LOCAL_PART.matcher(local);
        return m.matches() ? m : null;
    }

    /**
     * MAC for an agent Reply-To: HMAC-SHA256 over {@code "{ticketId}|{userId}|agent"}, first
     * {@link #AGENT_MAC_LENGTH} hex characters. The "agent" suffix keeps it from ever equalling
     * a MAC made for another purpose with the same key.
     */
    private static String signAgent(long ticketId, String userId, String secret) {
        return hmacHex(ticketId + "|" + userId + "|agent", secret).substring(0, AGENT_MAC_LENGTH);
    }

    private static String hmacHex(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }

    private static String sign(long ticketId, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(Long.toString(ticketId).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }
}
