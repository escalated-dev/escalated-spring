package dev.escalated.services.email.inbound;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.services.email.SenderAuthentication;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Parses Postmark's inbound webhook payload into an
 * {@link InboundMessage}. Postmark POSTs a JSON body with
 * {@code FromFull} / {@code ToFull} / {@code Subject} / {@code TextBody}
 * / {@code HtmlBody} / {@code Headers} / {@code Attachments} fields.
 *
 * <p>Register additional providers (Mailgun, SES) by implementing
 * {@link InboundEmailParser} as Spring {@code @Component}s — the
 * controller selects by {@link #name()}.
 */
@Component
public class PostmarkInboundParser implements InboundEmailParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String name() {
        return "postmark";
    }

    @Override
    public InboundMessage parse(Object rawPayload) {
        JsonNode root = MAPPER.valueToTree(rawPayload);

        JsonNode fromFull = root.path("FromFull");
        String fromEmail = fromFull.path("Email").asText(root.path("From").asText(""));
        String fromName = fromFull.path("Name").asText(null);

        String toEmail = root.path("OriginalRecipient").asText(null);
        if (toEmail == null || toEmail.isEmpty()) {
            toEmail = firstToEmail(root);
        }
        if (toEmail == null || toEmail.isEmpty()) {
            toEmail = root.path("To").asText("");
        }

        Map<String, String> headers = extractHeaders(root);

        return new InboundMessage(
                fromEmail,
                fromName,
                toEmail,
                root.path("Subject").asText(""),
                textOrNull(root, "TextBody"),
                textOrNull(root, "HtmlBody"),
                firstNonEmpty(textOrNull(root, "MessageID"), headers.get("Message-ID")),
                headers.get("In-Reply-To"),
                headers.get("References"),
                headers,
                extractAttachments(root),
                authentication(root)
        );
    }

    /**
     * Sender authentication from the first {@code Authentication-Results} header in Postmark's
     * {@code Headers} array, which lists the message's headers top first. Only that one is read:
     * it is the one the receiving server added, and later ones arrived with the message. It is
     * trusted only once its authserv-id is configured (see docs/agent-email-replies.md).
     */
    static SenderAuthentication.Result authentication(JsonNode root) {
        List<Map.Entry<String, String>> ordered = new ArrayList<>();
        JsonNode arr = root.path("Headers");
        if (arr.isArray()) {
            for (JsonNode entry : arr) {
                JsonNode name = entry.path("Name");
                JsonNode value = entry.path("Value");
                if (name.isValueNode() && value.isValueNode()) {
                    ordered.add(Map.entry(name.asText(""), value.asText("")));
                }
            }
        }
        return SenderAuthentication.fromOrderedHeaders(ordered);
    }

    private static String firstToEmail(JsonNode root) {
        JsonNode toFull = root.path("ToFull");
        if (!toFull.isArray()) {
            return null;
        }
        for (JsonNode entry : toFull) {
            String email = entry.path("Email").asText(null);
            if (email != null && !email.isEmpty()) {
                return email;
            }
        }
        return null;
    }

    private static Map<String, String> extractHeaders(JsonNode root) {
        Map<String, String> headers = new LinkedHashMap<>();
        JsonNode arr = root.path("Headers");
        if (!arr.isArray()) {
            return headers;
        }
        for (JsonNode entry : arr) {
            String name = entry.path("Name").asText(null);
            String value = entry.path("Value").asText(null);
            if (name != null && !name.isEmpty() && value != null) {
                headers.put(name, value);
            }
        }
        return headers;
    }

    private static List<InboundAttachment> extractAttachments(JsonNode root) {
        List<InboundAttachment> list = new ArrayList<>();
        JsonNode arr = root.path("Attachments");
        if (!arr.isArray()) {
            return list;
        }
        for (JsonNode entry : arr) {
            String name = entry.path("Name").asText("attachment");
            String contentType = entry.path("ContentType").asText("application/octet-stream");
            Long size = entry.has("ContentLength") ? entry.path("ContentLength").asLong() : null;
            list.add(new InboundAttachment(name, contentType, size, decode(textOrNull(entry, "Content")), null));
        }
        return list;
    }

    /**
     * An attachment's base64 content, line breaks allowed. Content that is not valid base64 is
     * left out (null), so one broken file does not refuse the whole message.
     */
    private static byte[] decode(String base64) {
        if (base64 == null) {
            return null;
        }
        try {
            return Base64.getMimeDecoder().decode(base64);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String textOrNull(JsonNode parent, String field) {
        JsonNode node = parent.path(field);
        return node.isMissingNode() || node.isNull() ? null : node.asText(null);
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return null;
    }
}
