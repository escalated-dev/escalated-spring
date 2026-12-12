package dev.escalated.services.email.inbound;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Verifies the signature Amazon SNS puts on every message it delivers over HTTP (SignatureVersion
 * 1, SHA1withRSA, and 2, SHA256withRSA), so SES receipt verdicts are only believed when Amazon sent
 * them. The signing certificate is fetched only from an Amazon SNS host over HTTPS on the default
 * port, without following redirects and with a timeout, and is cached by its URL.
 */
@Component
public class SnsSignatureVerifier {

    /** Loads the public key of the certificate at a URL that has already passed {@link #isSnsUrl}. */
    @FunctionalInterface
    public interface SigningKeyLoader {
        PublicKey load(URI certificateUrl) throws Exception;
    }

    private static final Logger log = LoggerFactory.getLogger(SnsSignatureVerifier.class);

    private static final Pattern SNS_HOST =
            Pattern.compile("^sns\\.[a-z0-9-]+\\.amazonaws\\.com(\\.cn)?$", Pattern.CASE_INSENSITIVE);
    private static final List<String> NOTIFICATION_KEYS =
            List.of("Message", "MessageId", "Subject", "Timestamp", "TopicArn", "Type");
    private static final List<String> CONFIRMATION_KEYS =
            List.of("Message", "MessageId", "SubscribeURL", "Timestamp", "Token", "TopicArn", "Type");
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_CERTIFICATE_BYTES = 64 * 1024;
    private static final int MAX_CACHED = 32;

    private final SigningKeyLoader loader;
    private final Map<String, PublicKey> cache = new ConcurrentHashMap<>();

    public SnsSignatureVerifier() {
        this(SnsSignatureVerifier::fetch);
    }

    public SnsSignatureVerifier(SigningKeyLoader loader) {
        this.loader = loader;
    }

    /** Whether {@code envelope} is a Notification, SubscriptionConfirmation or UnsubscribeConfirmation Amazon signed. */
    public boolean verify(JsonNode envelope) {
        if (envelope == null || !envelope.isObject()) {
            return false;
        }
        String version = text(envelope, "SignatureVersion");
        String algorithm = switch (version == null ? "" : version) {
            case "1" -> "SHA1withRSA";
            case "2" -> "SHA256withRSA";
            default -> null;
        };
        String signature = text(envelope, "Signature");
        String certificateUrl = text(envelope, "SigningCertURL");
        String stringToSign = stringToSign(envelope);
        if (algorithm == null || signature == null || stringToSign == null || !isSnsUrl(certificateUrl)) {
            return false;
        }
        try {
            byte[] signatureBytes = Base64.getDecoder().decode(signature);
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(key(certificateUrl));
            verifier.update(stringToSign.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(signatureBytes);
        } catch (Exception invalid) {
            log.warn("[SnsSignatureVerifier] SNS message signature not verified: {}", invalid.getClass().getSimpleName());
            return false;
        }
    }

    /** An https URL on an Amazon SNS host ({@code sns.<region>.amazonaws.com[.cn]}), default port, no user info. */
    public static boolean isSnsUrl(String url) {
        if (url == null || url.isEmpty()) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (Exception invalid) {
            return false;
        }
        return "https".equalsIgnoreCase(uri.getScheme())
                && uri.getRawUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getHost() != null
                && SNS_HOST.matcher(uri.getHost()).matches();
    }

    /** Amazon's string to sign for the envelope's type, or null for another type. */
    static String stringToSign(JsonNode envelope) {
        String type = text(envelope, "Type");
        List<String> keys = switch (type == null ? "" : type) {
            case "Notification" -> NOTIFICATION_KEYS;
            case "SubscriptionConfirmation", "UnsubscribeConfirmation" -> CONFIRMATION_KEYS;
            default -> null;
        };
        if (keys == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (String key : keys) {
            String value = text(envelope, key);
            if (value != null) {
                out.append(key).append('\n').append(value).append('\n');
            }
        }
        return out.toString();
    }

    private PublicKey key(String certificateUrl) throws Exception {
        PublicKey cached = cache.get(certificateUrl);
        if (cached != null) {
            return cached;
        }
        PublicKey loaded = loader.load(URI.create(certificateUrl));
        if (loaded == null) {
            throw new IOException("no key");
        }
        if (cache.size() >= MAX_CACHED) {
            cache.clear();
        }
        cache.put(certificateUrl, loaded);
        return loaded;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asText();
    }

    /** GETs the certificate: no redirects, 5 s to connect, 10 s in all, at most 64 KiB, valid today. */
    private static PublicKey fetch(URI url) throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        HttpResponse<InputStream> response = client.send(
                HttpRequest.newBuilder(url).timeout(REQUEST_TIMEOUT).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        try (InputStream in = response.body()) {
            if (response.statusCode() != 200) {
                throw new IOException("certificate request answered " + response.statusCode());
            }
            body = in.readNBytes(MAX_CERTIFICATE_BYTES + 1);
        }
        if (body.length > MAX_CERTIFICATE_BYTES) {
            throw new IOException("certificate too large");
        }
        X509Certificate certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(body));
        certificate.checkValidity();
        return certificate.getPublicKey();
    }
}
