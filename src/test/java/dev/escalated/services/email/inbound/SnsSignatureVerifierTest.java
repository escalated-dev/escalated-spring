package dev.escalated.services.email.inbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * SNS message signatures (SignatureVersion 1 and 2), as Amazon documents them: the string to sign,
 * the signing certificate's URL, and the certificate cache.
 */
class SnsSignatureVerifierTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode json(Map<String, Object> envelope) {
        return JSON.valueToTree(envelope);
    }

    private static Map<String, Object> notification() {
        return SnsTestSigning.notification("{\"mail\":{}}");
    }

    private static Map<String, Object> confirmation() {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("Type", "SubscriptionConfirmation");
        envelope.put("MessageId", "165545c9-2a5c-472c-8df2-7ff2be2b3b1b");
        envelope.put("Token", "2336412f37fb687f5d51e6e241d09c805a5a57b30d712f794cc5f6a988666d92768dd60a747ba6f3beb71854e285d6ad02428b09ceece29417f1f02d609c582afbacc99c583a916b9981dd2728f4ae6fdb82efd087cc3b7849e05798d2d2785c03b0879594eeac82c01f235d0e717736");
        envelope.put("TopicArn", "arn:aws:sns:us-east-1:123456789012:escalated-inbound");
        envelope.put("Message", "You have chosen to subscribe to the topic.");
        envelope.put("SubscribeURL", "https://sns.us-east-1.amazonaws.com/?Action=ConfirmSubscription&Token=2336");
        envelope.put("Timestamp", "2026-12-12T05:00:00.000Z");
        return envelope;
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "2"})
    void verifiesANotificationSignedWithEitherSignatureVersion(String version) {
        assertThat(SnsTestSigning.verifier().verify(json(SnsTestSigning.sign(notification(), version)))).isTrue();
    }

    @Test
    void verifiesASubscriptionConfirmation() {
        assertThat(SnsTestSigning.verifier().verify(json(SnsTestSigning.sign(confirmation())))).isTrue();
    }

    @Test
    void signsTheSubjectOnlyWhenTheNotificationHasOne() {
        Map<String, Object> withSubject = notification();
        withSubject.put("Subject", "Amazon SES Email Receipt Notification");
        Map<String, Object> signed = SnsTestSigning.sign(withSubject);
        assertThat(SnsTestSigning.verifier().verify(json(signed))).isTrue();

        signed.put("Subject", "Something else");
        assertThat(SnsTestSigning.verifier().verify(json(signed))).isFalse();
        signed.remove("Subject");
        assertThat(SnsTestSigning.verifier().verify(json(signed))).isFalse();
    }

    @Test
    void refusesAnEnvelopeChangedAfterSigning() {
        Map<String, Object> signed = SnsTestSigning.sign(notification());
        signed.put("Message", "{\"mail\":{},\"receipt\":{\"dmarcVerdict\":{\"status\":\"PASS\"}}}");
        assertThat(SnsTestSigning.verifier().verify(json(signed))).isFalse();

        Map<String, Object> confirmation = SnsTestSigning.sign(confirmation());
        confirmation.put("SubscribeURL", "https://sns.us-east-1.amazonaws.com/?Action=ConfirmSubscription&Token=other");
        assertThat(SnsTestSigning.verifier().verify(json(confirmation))).isFalse();
    }

    @Test
    void refusesAnUnsignedEnvelopeAnUnknownVersionAndAMalformedSignature() {
        AtomicInteger loads = new AtomicInteger();
        SnsSignatureVerifier verifier = SnsTestSigning.verifier(loads);
        assertThat(verifier.verify(json(notification()))).isFalse();

        Map<String, Object> version3 = SnsTestSigning.sign(notification());
        version3.put("SignatureVersion", "3");
        assertThat(verifier.verify(json(version3))).isFalse();

        Map<String, Object> garbled = SnsTestSigning.sign(notification());
        garbled.put("Signature", "not base64 at all!");
        assertThat(verifier.verify(json(garbled))).isFalse();

        Map<String, Object> wrongVersion = SnsTestSigning.sign(notification(), "2");
        wrongVersion.put("SignatureVersion", "1");
        assertThat(verifier.verify(json(wrongVersion))).isFalse();

        Map<String, Object> unknownType = SnsTestSigning.sign(notification());
        unknownType.put("Type", "Surprise");
        assertThat(verifier.verify(json(unknownType))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://sns.us-east-1.amazonaws.com/cert.pem",
        "https://sns.us-east-1.amazonaws.com:8443/cert.pem",
        "https://user@sns.us-east-1.amazonaws.com/cert.pem",
        "https://sns.us-east-1.amazonaws.com.evil.test/cert.pem",
        "https://evil.test/sns.us-east-1.amazonaws.com/cert.pem",
        "https://sqs.us-east-1.amazonaws.com/cert.pem",
        "https://sns.amazonaws.com/cert.pem",
        "https://sns.us_east_1.amazonaws.com/cert.pem",
        "/relative/cert.pem",
        "not a url",
        ""
    })
    void neverFetchesACertificateFromAnywhereButAnAmazonSnsHostOverHttps(String url) {
        AtomicInteger loads = new AtomicInteger();
        Map<String, Object> signed = SnsTestSigning.sign(notification());
        signed.put("SigningCertURL", url);

        assertThat(SnsTestSigning.verifier(loads).verify(json(signed))).isFalse();
        assertThat(loads).hasValue(0);
        assertThat(SnsSignatureVerifier.isSnsUrl(url)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://sns.us-east-1.amazonaws.com/SimpleNotificationService-abc.pem",
        "https://SNS.EU-WEST-2.AMAZONAWS.COM/SimpleNotificationService-abc.pem",
        "https://sns.cn-north-1.amazonaws.com.cn/SimpleNotificationService-abc.pem",
        "https://sns.us-east-1.amazonaws.com:443/SimpleNotificationService-abc.pem"
    })
    void acceptsAmazonSnsHostsOverHttps(String url) {
        assertThat(SnsSignatureVerifier.isSnsUrl(url)).isTrue();
    }

    @Test
    void loadsEachCertificateOnceAndDoesNotCacheAFailure() {
        AtomicInteger loads = new AtomicInteger();
        SnsSignatureVerifier verifier = SnsTestSigning.verifier(loads);
        assertThat(verifier.verify(json(SnsTestSigning.sign(notification())))).isTrue();
        assertThat(verifier.verify(json(SnsTestSigning.sign(confirmation())))).isTrue();
        assertThat(loads).hasValue(1);

        AtomicInteger attempts = new AtomicInteger();
        SnsSignatureVerifier failing = new SnsSignatureVerifier(url -> {
            attempts.incrementAndGet();
            throw new java.io.IOException("unreachable");
        });
        assertThat(failing.verify(json(SnsTestSigning.sign(notification())))).isFalse();
        assertThat(failing.verify(json(SnsTestSigning.sign(notification())))).isFalse();
        assertThat(attempts).hasValue(2);
    }

    @Test
    void theCertificateFetchNeverFollowsARedirect() throws Exception {
        AtomicInteger followed = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/cert.pem", exchange -> {
            exchange.getResponseHeaders().add("Location", "/elsewhere.pem");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/elsewhere.pem", exchange -> {
            followed.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/cert.pem");
            assertThatThrownBy(() -> SnsSignatureVerifier.fetch(url)).hasMessageContaining("302");
            assertThat(followed).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
