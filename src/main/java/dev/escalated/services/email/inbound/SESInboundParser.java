package dev.escalated.services.email.inbound;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import dev.escalated.services.email.SenderAuthentication;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.springframework.stereotype.Component;

/**
 * Parses AWS SES inbound mail delivered via SNS HTTP subscription.
 * SES receipt rules publish to an SNS topic; host apps subscribe via
 * HTTP and SNS POSTs the envelope to the unified
 * {@code /escalated/webhook/email/inbound?adapter=ses} webhook.
 *
 * <p>Handles two SNS envelope types:
 * <ul>
 *   <li>{@code Type=SubscriptionConfirmation} — throws
 *     {@link SESSubscriptionConfirmationException} carrying the
 *     {@code SubscribeURL} that the host must GET out-of-band to
 *     activate the subscription, only when the message's SNS signature
 *     verifies and the URL is on an Amazon SNS host.</li>
 *   <li>{@code Type=Notification} — parses the JSON-encoded
 *     {@code Message} field for {@code mail.commonHeaders}
 *     (from/to/subject) and the {@code mail.headers} array
 *     (Message-ID / In-Reply-To / References). Falls back to
 *     {@code mail.headers} when {@code commonHeaders} doesn't
 *     surface a threading field.</li>
 * </ul>
 *
 * <p>Best-effort MIME body extraction from the base64-encoded
 * {@code content} field when SES is configured with
 * {@code action.type=SNS} / {@code encoding=BASE64}. Uses
 * {@code jakarta.mail} — already transitively available via
 * Spring Boot's mail starter. Handles single-part {@code text/plain} +
 * {@code text/html} and {@code multipart/alternative} bodies.
 */
@Component
public class SESInboundParser implements InboundEmailParser {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SnsSignatureVerifier signatures;
    private final SesStorage storage;
    private final String bucket;
    private final String topic;

    public SESInboundParser() {
        this(new SnsSignatureVerifier());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SESInboundParser(SnsSignatureVerifier signatures) {
        this(signatures, new SesStorage(System.getenv()), System.getenv("ESCALATED_SES_S3_BUCKET"),
                System.getenv("ESCALATED_SES_TOPIC_ARN"));
    }

    SESInboundParser(SnsSignatureVerifier signatures, SesStorage storage, String bucket, String topic) {
        this.signatures = signatures;
        this.storage = storage;
        this.bucket = bucket;
        this.topic = topic;
    }

    @Override
    public String name() {
        return "ses";
    }

    @Override
    public InboundMessage parse(Object rawPayload) {
        JsonNode envelope = toJson(rawPayload);
        String snsType = text(envelope, "Type");

        switch (snsType) {
            case "SubscriptionConfirmation" -> {
                // The URL is handed on (and so logged) only when Amazon signed the message and it
                // points at Amazon SNS; anything else is refused without repeating it.
                String subscribeUrl = text(envelope, "SubscribeURL");
                if (!signatures.verify(envelope) || !SnsSignatureVerifier.isSnsUrl(subscribeUrl)) {
                    throw new IllegalArgumentException(
                            "SNS subscription confirmation is not signed by Amazon SNS; ignored");
                }
                throw new SESSubscriptionConfirmationException(
                        text(envelope, "TopicArn"),
                        subscribeUrl,
                        text(envelope, "Token"));
            }
            case "Notification" -> { /* fall through */ }
            default -> throw new IllegalArgumentException(
                    "Unsupported SNS envelope type: " + snsType);
        }

        String messageJson = text(envelope, "Message");
        if (messageJson.isEmpty()) {
            throw new IllegalArgumentException("SES notification has no Message body");
        }

        JsonNode notification;
        try {
            notification = MAPPER.readTree(messageJson);
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "SES notification Message is not valid JSON", e);
        }

        JsonNode mail = notification.path("mail");
        JsonNode common = mail.path("commonHeaders");

        FromAddress from = parseFirstAddressList(common.path("from"));
        FromAddress to = parseFirstAddressList(common.path("to"));

        String subject = text(common, "subject");
        String messageId = text(common, "messageId");
        String inReplyTo = text(common, "inReplyTo");
        String references = text(common, "references");

        Map<String, String> headers = extractHeaders(mail);
        if (messageId.isEmpty()) {
            messageId = headers.getOrDefault("Message-ID", "");
        }
        if (inReplyTo.isEmpty()) {
            inReplyTo = headers.getOrDefault("In-Reply-To", "");
        }
        if (references.isEmpty()) {
            references = headers.getOrDefault("References", "");
        }

        boolean verified = signatures.verify(envelope);
        JsonNode action = notification.path("receipt").path("action");
        String content = notification.path("content").asText("");
        BodyParts body;
        if (content.isEmpty() && "S3".equals(text(action, "type")) && bucket != null
                && !bucket.isBlank() && bucket.equals(text(action, "bucketName"))) {
            if (!verified || topic == null || topic.isBlank() || !topic.equals(text(envelope, "TopicArn"))) {
                throw new IllegalStateException("SES storage requires a verified notification from the configured topic");
            }
            body = parseMime(storage.read(bucket, text(action, "objectKey")));
        } else if ("UTF-8".equalsIgnoreCase(text(action, "encoding"))) {
            body = parseMime(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } else {
            body = extractBody(content);
        }

        return new InboundMessage(
                from.email(),
                from.name(),
                to.email(),
                subject,
                body.text(),
                body.html(),
                messageId.isEmpty() ? null : messageId,
                inReplyTo.isEmpty() ? null : inReplyTo,
                references.isEmpty() ? null : references,
                headers,
                null,
                // Verdicts count only when Amazon signed the notification. An unsigned or altered one
                // is still processed as mail, without sender authentication.
                verified ? authentication(notification) : null
        );
    }

    /**
     * Sender authentication from the SES receipt verdicts ({@code receipt.spfVerdict},
     * {@code dkimVerdict}, {@code dmarcVerdict}). Used only for a notification whose SNS signature
     * verifies; any {@code Authentication-Results} header inside the message is not read.
     */
    static SenderAuthentication.Result authentication(JsonNode notification) {
        JsonNode receipt = notification.path("receipt");
        JsonNode mail = notification.path("mail");
        List<String> dkimSignatures = new ArrayList<>();
        JsonNode headers = mail.path("headers");
        if (headers.isArray()) {
            for (JsonNode header : headers) {
                if ("DKIM-Signature".equalsIgnoreCase(text(header, "name"))) {
                    dkimSignatures.add(text(header, "value"));
                }
            }
        }
        String source = text(mail, "source");
        SenderAuthentication.Result result = SenderAuthentication.fromSesReceipt(verdict -> {
            JsonNode status = receipt.path(verdict).path("status");
            return status.isTextual() ? status.asText() : null;
        }, source.isEmpty() ? null : source, dkimSignatures);
        return result != null ? result
                : new SenderAuthentication.Result(SenderAuthentication.SOURCE_SES, null, null, null, null, List.of(), null, null);
    }

    private static JsonNode toJson(Object rawPayload) {
        try {
            if (rawPayload instanceof JsonNode node) {
                return node;
            }
            if (rawPayload instanceof String str) {
                return MAPPER.readTree(str);
            }
            if (rawPayload instanceof byte[] bytes) {
                return MAPPER.readTree(bytes);
            }
            return MAPPER.valueToTree(rawPayload);
        } catch (Exception e) {
            throw new IllegalArgumentException("Unparseable SES payload", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? "" : v.asText("");
    }

    private record FromAddress(String email, String name) {}

    /**
     * SES's {@code commonHeaders.from} / {@code .to} are arrays of
     * RFC 5322 strings like {@code ["Alice <alice@example.com>"]}.
     * Returns the first entry's email + display name.
     */
    private static FromAddress parseFirstAddressList(JsonNode arr) {
        if (!arr.isArray() || arr.isEmpty()) {
            return new FromAddress("", null);
        }
        String raw = arr.get(0).asText("").trim();
        if (raw.isEmpty()) {
            return new FromAddress("", null);
        }
        try {
            InternetAddress addr = new InternetAddress(raw, false);
            return new FromAddress(
                    addr.getAddress() == null ? "" : addr.getAddress(),
                    addr.getPersonal()
            );
        } catch (Exception e) {
            return new FromAddress(raw, null);
        }
    }

    private static Map<String, String> extractHeaders(JsonNode mail) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode arr = mail.path("headers");
        if (!arr.isArray()) {
            return out;
        }
        for (JsonNode entry : arr) {
            String name = text(entry, "name");
            String value = text(entry, "value");
            if (!name.isEmpty()) {
                out.put(name, value);
            }
        }
        return out;
    }

    private record BodyParts(String text, String html) {}

    /**
     * Decode the base64 {@code content} field and extract
     * {@code text/plain} + {@code text/html} parts via jakarta.mail.
     * Returns empty strings when content is absent, malformed, or
     * the MIME parse fails — the router still resolves via
     * threading metadata regardless.
     */
    private static BodyParts extractBody(String contentBase64) {
        if (contentBase64.isEmpty()) {
            return new BodyParts(null, null);
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(contentBase64);
        } catch (IllegalArgumentException e) {
            return new BodyParts(null, null);
        }

        return parseMime(raw);
    }

    private static BodyParts parseMime(byte[] raw) {
        try {
            Session session = Session.getDefaultInstance(new Properties(), null);
            MimeMessage msg = new MimeMessage(session, new ByteArrayInputStream(raw));
            Object content = msg.getContent();

            if (content instanceof MimeMultipart multipart) {
                return walkMultipart(multipart);
            }
            if (content instanceof String body) {
                String contentType = msg.getContentType();
                if (contentType != null && contentType.toLowerCase().startsWith("text/html")) {
                    return new BodyParts(null, body);
                }
                return new BodyParts(body, null);
            }
            return new BodyParts(null, null);
        } catch (Exception e) {
            return new BodyParts(null, null);
        }
    }

    private static BodyParts walkMultipart(MimeMultipart multipart) throws MessagingException {
        String text = null;
        String html = null;
        for (int i = 0; i < multipart.getCount(); i++) {
            var part = multipart.getBodyPart(i);
            try {
                Object partContent = part.getContent();
                String partType = part.getContentType() == null ? "" : part.getContentType().toLowerCase();
                if (partContent instanceof String s) {
                    if (partType.startsWith("text/plain") && text == null) {
                        text = s;
                    } else if (partType.startsWith("text/html") && html == null) {
                        html = s;
                    }
                } else if (partContent instanceof MimeMultipart nested) {
                    BodyParts nestedParts = walkMultipart(nested);
                    if (text == null) text = nestedParts.text();
                    if (html == null) html = nestedParts.html();
                }
            } catch (Exception ignored) {
                // continue to next part
            }
        }
        return new BodyParts(text, html);
    }
}
