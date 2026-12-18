package dev.escalated.services.email.inbound;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Reads a single raw message after SNS authentication. Never follow redirects with signed headers. */
class SesStorage {
    private static final int LIMIT = 40 * 1024 * 1024;
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private final Map<String, String> env;

    SesStorage(Map<String, String> env) {
        this.env = env;
    }

    private String option(String name, String fallback) {
        String value = env.get("ESCALATED_SES_S3_" + name);
        return value == null || value.isEmpty() ? env.getOrDefault(fallback, "") : value;
    }

    byte[] read(String bucket, String key) {
        String region = option("REGION", "ESCALATED_SES_REGION");
        if (region.isEmpty()) {
            region = "us-east-1";
        }
        if (!region.matches("[a-z0-9-]+") || !bucket.matches("[a-z0-9][a-z0-9.-]*[a-z0-9]")
                || key.isEmpty() || key.matches("(?s)(.*/)?\\.{1,2}(/.*)?")) {
            throw new IllegalStateException("Invalid SES S3 location");
        }
        boolean dotted = bucket.contains(".");
        String host = (dotted ? "" : bucket + ".") + "s3." + region + ".amazonaws.com";
        String path = (dotted ? "/" + bucket + "/" : "/") + URLEncoder.encode(key, StandardCharsets.UTF_8)
                .replace("+", "%20").replace("%2F", "/").replace("*", "%2A").replace("%7E", "~");
        try {
            Map<String, String> headers = sign(host, path, region, Instant.now());
            HttpURLConnection connection = open(URI.create("https://" + host + path));
            try {
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(30000);
                connection.setInstanceFollowRedirects(false);
                headers.forEach(connection::setRequestProperty);
                if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > LIMIT) {
                    throw new IllegalStateException("Unexpected SES S3 response");
                }
                try (InputStream stream = connection.getInputStream()) {
                    byte[] raw = stream.readNBytes(LIMIT + 1);
                    long size = connection.getContentLengthLong();
                    if (raw.length == 0 || raw.length > LIMIT || (size >= 0 && raw.length != size)) {
                        throw new IllegalStateException("Invalid stored SES message size");
                    }
                    return raw;
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException | GeneralSecurityException ex) {
            throw new IllegalStateException("Could not read stored SES message", ex);
        }
    }

    HttpURLConnection open(URI uri) throws IOException {
        return (HttpURLConnection) uri.toURL().openConnection();
    }

    Map<String, String> sign(String host, String path, String region, Instant now)
            throws GeneralSecurityException {
        String id = option("KEY", "AWS_ACCESS_KEY_ID");
        String secret = option("SECRET", "AWS_SECRET_ACCESS_KEY");
        String token = option("SESSION_TOKEN", "AWS_SESSION_TOKEN");
        if (id.isEmpty() || secret.isEmpty()) {
            throw new IllegalStateException("Missing SES S3 credentials");
        }
        String timestamp = TIMESTAMP.format(now);
        String[] parts = {timestamp.substring(0, 8), region, "s3", "aws4_request"};
        String scope = String.join("/", parts);
        String hash = sha256("");
        Map<String, String> headers = new TreeMap<>();
        headers.put("host", host);
        headers.put("x-amz-content-sha256", hash);
        headers.put("x-amz-date", timestamp);
        if (!token.isEmpty()) {
            headers.put("x-amz-security-token", token);
        }
        String names = String.join(";", headers.keySet());
        StringBuilder lines = new StringBuilder();
        headers.forEach((name, value) -> lines.append(name).append(':').append(value).append('\n'));
        String request = String.join("\n", "GET", path, "", lines.toString(), names, hash);
        String input = String.join("\n", "AWS4-HMAC-SHA256", timestamp, scope, sha256(request));
        byte[] signingKey = ("AWS4" + secret).getBytes(StandardCharsets.UTF_8);
        for (String part : parts) {
            signingKey = hmac(signingKey, part);
        }
        String signature = HexFormat.of().formatHex(hmac(signingKey, input));
        headers.remove("host");
        headers.put("Authorization", "AWS4-HMAC-SHA256 Credential=" + id + "/" + scope
                + ",SignedHeaders=" + names + ",Signature=" + signature);
        return headers;
    }

    private static String sha256(String value) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] hmac(byte[] key, String value) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }
}
