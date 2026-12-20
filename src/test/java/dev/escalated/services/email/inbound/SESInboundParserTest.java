package dev.escalated.services.email.inbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.services.email.SenderAuthentication;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SESInboundParserTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final SESInboundParser parser = new SESInboundParser(SnsTestSigning.verifier());

    private static Map<String, Object> confirmation(String subscribeUrl) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("Type", "SubscriptionConfirmation");
        envelope.put("MessageId", "165545c9-2a5c-472c-8df2-7ff2be2b3b1b");
        envelope.put("TopicArn", "arn:aws:sns:us-east-1:123:escalated-inbound");
        envelope.put("Message", "You have chosen to subscribe to the topic.");
        envelope.put("SubscribeURL", subscribeUrl);
        envelope.put("Token", "abc");
        envelope.put("Timestamp", "2026-12-12T05:00:00.000Z");
        return envelope;
    }

    private static String sesMessageWithVerdicts() throws Exception {
        return MAPPER.writeValueAsString(Map.of(
                "mail", Map.of(
                        "source", "dana@example.com",
                        "commonHeaders", Map.of("from", List.of("dana@example.com"), "to", List.of("support@d.test"),
                                "subject", "x")),
                "receipt", Map.of(
                        "spfVerdict", Map.of("status", "PASS"),
                        "dkimVerdict", Map.of("status", "PASS"),
                        "dmarcVerdict", Map.of("status", "PASS"))));
    }

    @Test
    void storedMessageRequiresVerifiedTopicBeforeReading() throws Exception {
        String message = MAPPER.writeValueAsString(Map.of("mail", Map.of(),
                "receipt", Map.of("action", Map.of("type", "S3",
                        "bucketName", "mail.example.org", "objectKey", "inbound/1"))));
        Map<String, Object> envelope = SnsTestSigning.notification(message);
        SesStorage storage = org.mockito.Mockito.mock(SesStorage.class);
        SESInboundParser reader = new SESInboundParser(SnsTestSigning.verifier(), storage,
                "mail.example.org", envelope.get("TopicArn").toString());
        assertThatThrownBy(() -> reader.parse(envelope)).isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verifyNoInteractions(storage);
        org.mockito.Mockito.when(storage.read("mail.example.org", "inbound/1")).thenReturn(
                "Content-Type: text/plain\r\n\r\nHello".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(reader.parse(SnsTestSigning.sign(envelope)).bodyText()).isEqualTo("Hello");
    }

    @Test
    void storedMessageKeepsItsAttachments() throws Exception {
        String message = MAPPER.writeValueAsString(Map.of("mail", Map.of(),
                "receipt", Map.of("action", Map.of("type", "S3",
                        "bucketName", "mail.example.org", "objectKey", "inbound/2"))));
        Map<String, Object> envelope = SnsTestSigning.notification(message);
        SesStorage storage = org.mockito.Mockito.mock(SesStorage.class);
        String mime = "Content-Type: multipart/mixed; boundary=\"b1\"\r\n\r\n"
                + "--b1\r\nContent-Type: text/plain\r\n\r\nSee attached\r\n"
                + "--b1\r\nContent-Type: application/pdf; name=\"report.pdf\"\r\n"
                + "Content-Disposition: attachment; filename=\"report.pdf\"\r\n"
                + "Content-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getEncoder().encodeToString("%PDF-1.4 data".getBytes()) + "\r\n"
                + "--b1--\r\n";
        org.mockito.Mockito.when(storage.read("mail.example.org", "inbound/2")).thenReturn(
                mime.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        SESInboundParser reader = new SESInboundParser(SnsTestSigning.verifier(), storage,
                "mail.example.org", envelope.get("TopicArn").toString());

        InboundMessage parsed = reader.parse(SnsTestSigning.sign(envelope));

        assertThat(parsed.bodyText()).isEqualTo("See attached");
        assertThat(parsed.attachments()).hasSize(1);
        InboundAttachment attachment = parsed.attachments().get(0);
        assertThat(attachment.name()).isEqualTo("report.pdf");
        assertThat(attachment.contentType()).isEqualTo("application/pdf");
        assertThat(attachment.content()).isEqualTo("%PDF-1.4 data".getBytes());
        assertThat(attachment.sizeBytes()).isEqualTo(13L);
    }

    @Test
    void moreThanAHundredAttachmentsKeepsTheMessageAndTheFirstHundred() throws Exception {
        StringBuilder mime = new StringBuilder("Content-Type: multipart/mixed; boundary=\"b1\"\r\n\r\n"
                + "--b1\r\nContent-Type: text/plain\r\n\r\nMany files\r\n");
        for (int i = 1; i <= 102; i++) {
            mime.append("--b1\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=\"f")
                    .append(i).append(".txt\"\r\n\r\nfile ").append(i).append("\r\n");
        }
        mime.append("--b1--\r\n");

        InboundMessage parsed = parser.parse(sesInline(mime.toString(), "UTF8"));

        assertThat(parsed.bodyText()).isEqualTo("Many files");
        assertThat(parsed.attachments()).hasSize(100);
        assertThat(parsed.attachments().get(99).name()).isEqualTo("f100.txt");
    }

    /**
     * The SNS action's encoding is "UTF8" (the default) or "BASE64"; the sample notification in
     * the SES documentation carries raw MIME and no encoding at all.
     */
    @Test
    void inlineUtf8ContentIsReadAsRawMime() throws Exception {
        String mime = "From: alice@example.com\r\nSubject: Hi\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n"
                + "Café body";
        for (String encoding : new String[] {"UTF8", "UTF-8", null}) {
            assertThat(parser.parse(sesInline(mime, encoding)).bodyText())
                    .as("encoding %s", encoding).isEqualTo("Café body");
        }
    }

    @Test
    void inlineBase64ContentIsDecoded() throws Exception {
        String mime = "From: alice@example.com\r\nContent-Type: text/plain\r\n\r\nEncoded body";
        String content = Base64.getEncoder().encodeToString(mime.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (String encoding : new String[] {"BASE64", "Base64"}) {
            assertThat(parser.parse(sesInline(content, encoding)).bodyText()).isEqualTo("Encoded body");
        }
    }

    private static Map<String, Object> sesInline(String content, String encoding) throws Exception {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("type", "SNS");
        if (encoding != null) {
            action.put("encoding", encoding);
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("Type", "Notification");
        envelope.put("Message", MAPPER.writeValueAsString(Map.of("mail", Map.of(),
                "receipt", Map.of("action", action), "content", content)));
        return envelope;
    }

    @Test
    void storageSignsTheExactKeyAndRejectsPartialContent() throws Exception {
        var connection = org.mockito.Mockito.mock(java.net.HttpURLConnection.class);
        org.mockito.Mockito.when(connection.getResponseCode()).thenReturn(206);
        SesStorage storage = new SesStorage(Map.of("ESCALATED_SES_S3_KEY", "testkey",
                "ESCALATED_SES_S3_SECRET", "testsecret", "ESCALATED_SES_S3_SESSION_TOKEN", "temporary")) {
            @Override
            java.net.HttpURLConnection open(java.net.URI uri) {
                assertThat(uri.toString()).isEqualTo("https://s3.us-east-1.amazonaws.com/mail.example.org/mail/a%20%2Bb");
                return connection;
            }
        };
        assertThat(storage.sign("s3.us-east-1.amazonaws.com", "/mail.example.org/mail/a%20%2Bb",
                "us-east-1", java.time.Instant.parse("2026-12-18T00:00:00Z")).get("Authorization"))
                .endsWith("0b9bbbbc16892bd6d367398b2c4feb3cbe2fc5d78a95f9c491e944beaa8143d5");
        assertThatThrownBy(() -> storage.read("mail.example.org", "mail/a +b"))
                .isInstanceOf(IllegalStateException.class);
        org.mockito.Mockito.verify(connection).setInstanceFollowRedirects(false);
        org.mockito.Mockito.verify(connection).disconnect();
    }

    @Test
    void nameIsSes() {
        assertThat(parser.name()).isEqualTo("ses");
    }

    @Test
    void subscriptionConfirmationThrowsWithSubscribeUrl() {
        var envelope = SnsTestSigning.sign(
                confirmation("https://sns.us-east-1.amazonaws.com/?Action=ConfirmSubscription&Token=x"));

        assertThatExceptionOfType(SESSubscriptionConfirmationException.class)
                .isThrownBy(() -> parser.parse(envelope))
                .matches(ex -> ex.getTopicArn().equals("arn:aws:sns:us-east-1:123:escalated-inbound"))
                .matches(ex -> ex.getSubscribeUrl().contains("ConfirmSubscription"))
                .matches(ex -> ex.getToken().equals("abc"));
    }

    @Test
    void neverSurfacesTheSubscribeUrlOfAnUnsignedConfirmation() {
        String url = "https://sns.us-east-1.amazonaws.com/?Action=ConfirmSubscription&Token=x";

        assertThatThrownBy(() -> parser.parse(confirmation(url)))
                .isInstanceOf(IllegalArgumentException.class)
                .isNotInstanceOf(SESSubscriptionConfirmationException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(url));
    }

    @Test
    void neverSurfacesASubscribeUrlOffAmazonSnsEvenWhenSigned() {
        String url = "https://attacker.test/?Action=ConfirmSubscription&Token=x";

        assertThatThrownBy(() -> parser.parse(SnsTestSigning.sign(confirmation(url))))
                .isInstanceOf(IllegalArgumentException.class)
                .isNotInstanceOf(SESSubscriptionConfirmationException.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain(url));
    }

    @Test
    void reportsMissingSesVerdictsIndependentlyOfTheHeaderTrustList() throws Exception {
        var message = MAPPER.writeValueAsString(Map.of("mail", Map.of("source", "dana@example.com"), "receipt", Map.of()));
        var parsed = parser.parse(SnsTestSigning.sign(SnsTestSigning.notification(message)));
        assertThat(SenderAuthentication.evaluate(parsed.authentication(), "example.com", List.of("mx.example.com")))
                .isEqualTo(SenderAuthentication.Verdict.NOT_CONFIGURED);
    }

    @Test
    void keepsTheSesVerdictsOfASignedNotification() throws Exception {
        InboundMessage msg = parser.parse(SnsTestSigning.sign(SnsTestSigning.notification(sesMessageWithVerdicts())));

        assertThat(msg.authentication()).isNotNull();
        assertThat(msg.authentication().dmarc()).isEqualTo("pass");
    }

    @Test
    void dropsOnlyTheVerdictsOfAnUnsignedOrForgedNotification() throws Exception {
        InboundMessage unsigned = parser.parse(SnsTestSigning.notification(sesMessageWithVerdicts()));
        assertThat(unsigned.authentication()).isNull();
        assertThat(unsigned.fromEmail()).isEqualTo("dana@example.com");
        assertThat(unsigned.subject()).isEqualTo("x");

        Map<String, Object> forged = SnsTestSigning.sign(SnsTestSigning.notification("{\"mail\":{}}"));
        forged.put("Message", sesMessageWithVerdicts());
        InboundMessage tampered = parser.parse(forged);
        assertThat(tampered.authentication()).isNull();
        assertThat(tampered.fromEmail()).isEqualTo("dana@example.com");
    }

    @Test
    void notificationExtractsThreadingMetadata() throws Exception {
        var sesMessage = Map.of(
                "notificationType", "Received",
                "mail", Map.of(
                        "source", "alice@example.com",
                        "destination", List.of("support@example.com"),
                        "headers", List.of(
                                Map.of("name", "From", "value", "Alice <alice@example.com>"),
                                Map.of("name", "To", "value", "support@example.com"),
                                Map.of("name", "Subject", "value", "[ESC-42] Re: Help"),
                                Map.of("name", "Message-ID", "value", "<external-xyz@mail.alice.com>"),
                                Map.of("name", "In-Reply-To", "value", "<ticket-42@support.example.com>"),
                                Map.of("name", "References", "value", "<ticket-42@support.example.com> <prev@mail.com>")
                        ),
                        "commonHeaders", Map.of(
                                "from", List.of("Alice <alice@example.com>"),
                                "to", List.of("support@example.com"),
                                "subject", "[ESC-42] Re: Help"
                        )
                )
        );
        var envelope = Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(sesMessage)
        );

        InboundMessage msg = parser.parse(envelope);

        assertThat(msg.fromEmail()).isEqualTo("alice@example.com");
        assertThat(msg.fromName()).isEqualTo("Alice");
        assertThat(msg.toEmail()).isEqualTo("support@example.com");
        assertThat(msg.subject()).isEqualTo("[ESC-42] Re: Help");
        assertThat(msg.messageId()).isEqualTo("<external-xyz@mail.alice.com>");
        assertThat(msg.inReplyTo()).isEqualTo("<ticket-42@support.example.com>");
        assertThat(msg.references()).contains("ticket-42@support.example.com");
        assertThat(msg.headers()).containsEntry("From", "Alice <alice@example.com>");
    }

    @Test
    void notificationDecodesPlainTextBody() throws Exception {
        String rawMime = "From: alice@example.com\r\n"
                + "To: support@example.com\r\n"
                + "Subject: Hi\r\n"
                + "Content-Type: text/plain; charset=\"utf-8\"\r\n"
                + "\r\n"
                + "This is the plain text body.";
        String contentB64 = Base64.getEncoder().encodeToString(rawMime.getBytes());

        var envelope = Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(Map.of(
                        "mail", Map.of(
                                "commonHeaders", Map.of(
                                        "from", List.of("alice@example.com"),
                                        "to", List.of("support@example.com"),
                                        "subject", "Hi")),
                        "content", contentB64
                ))
        );

        InboundMessage msg = parser.parse(envelope);

        assertThat(msg.bodyText()).contains("This is the plain text body.");
    }

    @Test
    void notificationDecodesMultipartBody() throws Exception {
        String boundary = "boundary-abc";
        String rawMime = "From: alice@example.com\r\n"
                + "To: support@example.com\r\n"
                + "Subject: Hi\r\n"
                + "Content-Type: multipart/alternative; boundary=\"" + boundary + "\"\r\n"
                + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Type: text/plain; charset=\"utf-8\"\r\n"
                + "\r\n"
                + "Plain body\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Type: text/html; charset=\"utf-8\"\r\n"
                + "\r\n"
                + "<p>HTML body</p>\r\n"
                + "--" + boundary + "--\r\n";
        String contentB64 = Base64.getEncoder().encodeToString(rawMime.getBytes());

        var envelope = Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(Map.of(
                        "mail", Map.of(
                                "commonHeaders", Map.of(
                                        "from", List.of("alice@example.com"),
                                        "to", List.of("support@example.com"),
                                        "subject", "Hi")),
                        "content", contentB64
                ))
        );

        InboundMessage msg = parser.parse(envelope);

        assertThat(msg.bodyText()).contains("Plain body");
        assertThat(msg.bodyHtml()).contains("<p>HTML body</p>");
    }

    @Test
    void notificationMissingContentLeavesBodyEmpty() throws Exception {
        var envelope = Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(Map.of(
                        "mail", Map.of(
                                "commonHeaders", Map.of(
                                        "from", List.of("alice@example.com"),
                                        "to", List.of("support@example.com"),
                                        "subject", "Hi"))
                ))
        );

        InboundMessage msg = parser.parse(envelope);

        assertThat(msg.bodyText()).isNull();
        assertThat(msg.bodyHtml()).isNull();
        assertThat(msg.fromEmail()).isEqualTo("alice@example.com");
    }

    @Test
    void unknownEnvelopeTypeThrows() {
        assertThatThrownBy(() -> parser.parse(Map.of("Type", "UnknownType")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported SNS envelope type");
    }

    @Test
    void missingMessageFieldThrows() {
        assertThatThrownBy(() -> parser.parse(Map.of("Type", "Notification")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no Message body");
    }

    @Test
    void malformedMessageJsonThrows() {
        assertThatThrownBy(() -> parser.parse(Map.of(
                "Type", "Notification",
                "Message", "not json at all")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void fallsBackToHeadersArrayForThreadingFields() throws Exception {
        var envelope = Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(Map.of(
                        "mail", Map.of(
                                "headers", List.of(
                                        Map.of("name", "Message-ID", "value", "<fallback@mail.com>"),
                                        Map.of("name", "In-Reply-To", "value", "<ticket-99@support.example.com>")
                                ),
                                "commonHeaders", Map.of(
                                        "from", List.of("alice@example.com"),
                                        "to", List.of("support@example.com"),
                                        "subject", "Fallback"))
                ))
        );

        InboundMessage msg = parser.parse(envelope);

        assertThat(msg.messageId()).isEqualTo("<fallback@mail.com>");
        assertThat(msg.inReplyTo()).isEqualTo("<ticket-99@support.example.com>");
    }

    @Test
    void acceptsRawJsonString() throws Exception {
        String bodyJson = MAPPER.writeValueAsString(Map.of(
                "Type", "Notification",
                "Message", MAPPER.writeValueAsString(Map.of(
                        "mail", Map.of(
                                "commonHeaders", Map.of(
                                        "from", List.of("alice@example.com"),
                                        "to", List.of("support@example.com"),
                                        "subject", "Hi"))
                ))
        ));

        InboundMessage msg = parser.parse(bodyJson);

        assertThat(msg.fromEmail()).isEqualTo("alice@example.com");
    }
}
