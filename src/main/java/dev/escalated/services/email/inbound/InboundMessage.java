package dev.escalated.services.email.inbound;

import dev.escalated.services.email.SenderAuthentication;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Transport-agnostic representation of an inbound email, independent
 * of the source adapter (Postmark, Mailgun, SES, IMAP, etc.).
 *
 * <p>Adapters normalize their webhook payload into this shape; the
 * {@link InboundEmailRouter} then resolves it to a ticket by parsing
 * canonical Message-IDs out of {@code inReplyTo} / {@code references}
 * and verifying the signed Reply-To on {@code toEmail}.
 *
 * <p>{@code authentication} carries the sender-authentication results from
 * the receiving side (SES receipt verdicts, or the first
 * {@code Authentication-Results} header), or null when the adapter has none.
 * Only agent replies by email read it (see docs/agent-email-replies.md).
 *
 * <p>Mirrors the NestJS reference and the per-framework ports.
 */
public record InboundMessage(
        String fromEmail,
        String fromName,
        String toEmail,
        String subject,
        String bodyText,
        String bodyHtml,
        String messageId,
        String inReplyTo,
        String references,
        Map<String, String> headers,
        List<InboundAttachment> attachments,
        SenderAuthentication.Result authentication
) {

    private static final Pattern ADDRESS = Pattern.compile("[^\\s<>,;:\"'()]+@[^\\s<>,;:\"'()]+");
    private static final List<String> RECIPIENT_HEADERS = List.of("to", "delivered-to", "x-original-to");

    public InboundMessage {
        headers = headers == null ? Map.of() : headers;
        attachments = attachments == null ? List.of() : attachments;
    }

    /** A message without sender-authentication results. */
    public InboundMessage(
            String fromEmail,
            String fromName,
            String toEmail,
            String subject,
            String bodyText,
            String bodyHtml,
            String messageId,
            String inReplyTo,
            String references,
            Map<String, String> headers,
            List<InboundAttachment> attachments) {
        this(fromEmail, fromName, toEmail, subject, bodyText, bodyHtml, messageId, inReplyTo, references, headers,
                attachments, null);
    }

    /** This message with {@code authentication} as its sender-authentication results. */
    public InboundMessage withAuthentication(SenderAuthentication.Result authentication) {
        return new InboundMessage(fromEmail, fromName, toEmail, subject, bodyText, bodyHtml, messageId, inReplyTo,
                references, headers, attachments, authentication);
    }

    /**
     * Best body content (plain text preferred, HTML fallback).
     */
    public String body() {
        if (bodyText != null && !bodyText.isEmpty()) {
            return bodyText;
        }
        return bodyHtml != null ? bodyHtml : "";
    }

    /**
     * Every address this message was delivered to, as far as we can tell: the adapter's
     * recipient, then the {@code To}, {@code Delivered-To} and {@code X-Original-To} headers, in
     * that order, without duplicates (compared ignoring case; the first spelling is kept, since a
     * user id in the address may be case-sensitive).
     */
    public List<String> recipientAddresses() {
        List<String> values = new ArrayList<>();
        values.add(toEmail);
        for (String wanted : RECIPIENT_HEADERS) {
            for (Map.Entry<String, String> header : headers.entrySet()) {
                if (header.getKey() != null && wanted.equalsIgnoreCase(header.getKey().trim())) {
                    values.add(header.getValue());
                }
            }
        }
        Map<String, String> addresses = new LinkedHashMap<>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            Matcher m = ADDRESS.matcher(value);
            while (m.find()) {
                addresses.putIfAbsent(m.group().toLowerCase(Locale.ROOT), m.group());
            }
        }
        return new ArrayList<>(addresses.values());
    }

    /** The domain of the From address, lower-cased; empty when it has none. */
    public String fromDomain() {
        if (fromEmail == null) {
            return "";
        }
        int at = fromEmail.lastIndexOf('@');
        return at < 0 ? "" : fromEmail.substring(at + 1).trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Whether the message was sent automatically rather than by a person (an out-of-office or
     * other responder): {@code Auto-Submitted} other than {@code no} (RFC 3834),
     * {@code Precedence} bulk, junk or auto_reply, or an {@code X-Autoreply} or
     * {@code X-Autorespond} header. Header names are matched without regard to case.
     */
    public boolean isAutoReply() {
        String autoSubmitted = header("Auto-Submitted").split(";", 2)[0].trim();
        if (!autoSubmitted.isEmpty() && !"no".equals(autoSubmitted)) {
            return true;
        }
        String precedence = header("Precedence");
        if ("bulk".equals(precedence) || "junk".equals(precedence) || "auto_reply".equals(precedence)) {
            return true;
        }
        return !header("X-Autoreply").isEmpty() || !header("X-Autorespond").isEmpty();
    }

    /** A header's value, trimmed and lower-cased; empty when the message has no such header. */
    private String header(String name) {
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (header.getKey() != null && name.equalsIgnoreCase(header.getKey().trim())) {
                return header.getValue() == null ? "" : header.getValue().trim().toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }
}
