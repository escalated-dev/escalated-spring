package dev.escalated.services.email.inbound;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.services.email.SenderAuthentication;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Parses Mailgun's inbound webhook payload into an
 * {@link InboundMessage}. Mailgun POSTs {@code multipart/form-data}
 * with snake-case field names: {@code sender}, {@code recipient},
 * {@code subject}, {@code body-plain}, {@code body-html},
 * {@code Message-Id}, {@code In-Reply-To}, {@code References}, plus
 * a JSON-encoded {@code attachments} field and {@code message-headers},
 * every header of the message as a JSON array of {@code [name, value]}
 * pairs.
 *
 * <p>Every header in {@code message-headers} is kept, so later checks
 * (such as the receiving server's {@code Authentication-Results}) can
 * read them. A header that appears more than once keeps its first
 * value: headers are prepended in transit, so the first one is the one
 * the receiving server (Mailgun) added. The threading headers come from
 * the top-level fields as before.
 *
 * <p>The Spring controller already ingests a
 * {@code Map<String,Object>} from the webhook body, so this parser
 * just reads from that map.
 *
 * <p>Mailgun hosts attachment content behind provider URLs (for
 * large attachments); we carry the URL through in
 * {@link InboundAttachment#downloadUrl} so a follow-up worker can
 * fetch + persist out-of-band.
 */
@Component
public class MailgunInboundParser implements InboundEmailParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String name() {
        return "mailgun";
    }

    @Override
    public InboundMessage parse(Object rawPayload) {
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = rawPayload instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : MAPPER.convertValue(rawPayload, new TypeReference<Map<String, Object>>() {});

        String fromEmail = stringAt(payload, "sender");
        if (fromEmail == null || fromEmail.isEmpty()) {
            fromEmail = stringAt(payload, "from");
        }
        String fromName = extractFromName(stringAt(payload, "from"));

        String toEmail = stringAt(payload, "recipient");
        if (toEmail == null || toEmail.isEmpty()) {
            toEmail = stringAt(payload, "To");
        }

        Map<String, String> headers = new LinkedHashMap<>();
        putIfNonEmpty(headers, "Message-ID", stringAt(payload, "Message-Id"));
        putIfNonEmpty(headers, "In-Reply-To", stringAt(payload, "In-Reply-To"));
        putIfNonEmpty(headers, "References", stringAt(payload, "References"));
        for (Map.Entry<String, String> header : messageHeaders(payload.get("message-headers")).entrySet()) {
            boolean present = headers.keySet().stream().anyMatch(name -> name.equalsIgnoreCase(header.getKey()));
            if (!present) {
                headers.put(header.getKey(), header.getValue());
            }
        }

        return new InboundMessage(
                fromEmail == null ? "" : fromEmail,
                fromName,
                toEmail == null ? "" : toEmail,
                stringAt(payload, "subject"),
                stringAt(payload, "body-plain"),
                stringAt(payload, "body-html"),
                stringAt(payload, "Message-Id"),
                stringAt(payload, "In-Reply-To"),
                stringAt(payload, "References"),
                headers,
                extractAttachments(stringAt(payload, "attachments")),
                authentication(payload.get("message-headers"))
        );
    }

    /**
     * Sender authentication from the first {@code Authentication-Results} header in
     * {@code message-headers}, which Mailgun sends in message order, top first. Only that one is
     * read: it is the one the receiving server added, and later ones arrived with the message. It
     * is trusted only once its authserv-id is configured (see docs/agent-email-replies.md).
     */
    static SenderAuthentication.Result authentication(Object raw) {
        List<Map.Entry<String, String>> ordered = new ArrayList<>();
        for (Object pair : headerPairs(raw)) {
            if (pair instanceof List<?> entry && entry.size() == 2 && entry.get(0) != null && entry.get(1) != null) {
                ordered.add(Map.entry(entry.get(0).toString(), entry.get(1).toString()));
            }
        }
        return SenderAuthentication.fromOrderedHeaders(ordered);
    }

    private static List<?> headerPairs(Object raw) {
        if (raw == null) {
            return List.of();
        }
        try {
            return raw instanceof List<?> list ? list
                    : MAPPER.readValue(raw.toString(), new TypeReference<List<Object>>() {});
        } catch (Exception malformed) {
            return List.of();
        }
    }

    private static String stringAt(Map<String, Object> payload, String key) {
        Object v = payload.get(key);
        return v == null ? null : v.toString();
    }

    /**
     * Mailgun's {@code message-headers}: a JSON array of {@code [name, value]} pairs (a string in
     * a form post, already a list when the body was JSON). The first value of a repeated header
     * wins. Anything malformed is skipped.
     */
    static Map<String, String> messageHeaders(Object raw) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (Object pair : headerPairs(raw)) {
            if (!(pair instanceof List<?> entry) || entry.size() != 2 || entry.get(0) == null || entry.get(1) == null) {
                continue;
            }
            String name = entry.get(0).toString().trim();
            if (name.isEmpty()) {
                continue;
            }
            boolean seen = headers.keySet().stream().anyMatch(existing -> existing.equalsIgnoreCase(name));
            if (!seen) {
                headers.put(name, entry.get(1).toString());
            }
        }
        return headers;
    }

    private static void putIfNonEmpty(Map<String, String> headers, String key, String value) {
        if (value != null && !value.isEmpty()) {
            headers.put(key, value);
        }
    }

    /**
     * Mailgun's {@code from} field is typically
     * {@code "Full Name <email@host>"} — extract the display name
     * portion. Returns {@code null} when the input has no angle-
     * bracketed email (bare email address).
     */
    private static String extractFromName(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        int angle = raw.indexOf('<');
        if (angle <= 0) {
            return null;
        }
        String name = raw.substring(0, angle).trim();
        // Strip surrounding quotes if present.
        if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
            name = name.substring(1, name.length() - 1);
        }
        return name.isEmpty() ? null : name;
    }

    private static List<InboundAttachment> extractAttachments(String attachmentsJson) {
        if (attachmentsJson == null || attachmentsJson.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            List<Map<String, Object>> entries = MAPPER.readValue(
                    attachmentsJson, new TypeReference<List<Map<String, Object>>>() {});
            List<InboundAttachment> list = new ArrayList<>();
            for (Map<String, Object> entry : entries) {
                String name = stringAt(entry, "name");
                String contentType = stringAt(entry, "content-type");
                Long size = entry.get("size") instanceof Number n ? n.longValue() : null;
                String url = stringAt(entry, "url");
                list.add(new InboundAttachment(
                        name == null ? "attachment" : name,
                        contentType == null ? "application/octet-stream" : contentType,
                        size,
                        null,
                        url
                ));
            }
            return list;
        } catch (Exception ex) {
            return new ArrayList<>();
        }
    }
}
