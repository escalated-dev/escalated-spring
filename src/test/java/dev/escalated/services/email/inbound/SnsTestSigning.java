package dev.escalated.services.email.inbound;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Signs SNS envelopes the way Amazon SNS does, with a key made for the test run, and builds a
 * verifier whose key loader hands back that key instead of fetching a certificate.
 */
public final class SnsTestSigning {

    public static final String CERT_URL =
            "https://sns.us-east-1.amazonaws.com/SimpleNotificationService-0000000000000000000000.pem";

    private static final KeyPair KEYS = generate();

    private SnsTestSigning() {
    }

    /** A verifier that knows the test key; {@code loads} counts how often it was asked for it. */
    public static SnsSignatureVerifier verifier(AtomicInteger loads) {
        return new SnsSignatureVerifier(url -> {
            if (loads != null) {
                loads.incrementAndGet();
            }
            return KEYS.getPublic();
        });
    }

    public static SnsSignatureVerifier verifier() {
        return verifier(null);
    }

    /** {@code envelope} plus SignatureVersion, SigningCertURL and Signature, signed with the test key. */
    public static Map<String, Object> sign(Map<String, Object> envelope, String version) {
        Map<String, Object> signed = new LinkedHashMap<>(envelope);
        signed.put("SignatureVersion", version);
        signed.put("SigningCertURL", CERT_URL);
        try {
            Signature signer = Signature.getInstance("1".equals(version) ? "SHA1withRSA" : "SHA256withRSA");
            signer.initSign(KEYS.getPrivate());
            signer.update(stringToSign(envelope).getBytes(StandardCharsets.UTF_8));
            signed.put("Signature", Base64.getEncoder().encodeToString(signer.sign()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return signed;
    }

    public static Map<String, Object> sign(Map<String, Object> envelope) {
        return sign(envelope, "2");
    }

    /** Amazon's documented string to sign, written out here independently of the verifier. */
    static String stringToSign(Map<String, Object> envelope) {
        List<String> keys = "Notification".equals(envelope.get("Type"))
                ? List.of("Message", "MessageId", "Subject", "Timestamp", "TopicArn", "Type")
                : List.of("Message", "MessageId", "SubscribeURL", "Timestamp", "Token", "TopicArn", "Type");
        List<String> lines = new ArrayList<>();
        for (String key : keys) {
            Object value = envelope.get(key);
            if (value != null) {
                lines.add(key);
                lines.add(String.valueOf(value));
            }
        }
        return String.join("\n", lines) + "\n";
    }

    /** A Notification envelope around {@code message} (the SES JSON). */
    public static Map<String, Object> notification(String message) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("Type", "Notification");
        envelope.put("MessageId", "22b80b92-fdea-4c2c-8f9d-bdfb0c7bf324");
        envelope.put("TopicArn", "arn:aws:sns:us-east-1:123456789012:escalated-inbound");
        envelope.put("Message", message);
        envelope.put("Timestamp", "2026-12-12T05:00:00.000Z");
        return envelope;
    }

    private static KeyPair generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
