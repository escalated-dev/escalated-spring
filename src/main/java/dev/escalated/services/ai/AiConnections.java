package dev.escalated.services.ai;

import dev.escalated.models.AiConnection;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Connections as AI assist uses them: their key opened for one call, and as the admin page shows them. */
@Component
public class AiConnections {

    /** What a key field shows, and what posting it back means: keep the saved key. */
    public static final String MASK = "********";

    public static final String KEY_UNREADABLE = "The saved API key cannot be read, so the encryption secret"
            + " (escalated.guest-access.secret) has changed. Enter the API key again.";

    private static final Pattern MASKED = Pattern.compile("^.{0,3}\\*{3,}$");

    private final AiSecrets secrets;

    public AiConnections(AiSecrets secrets) {
        this.secrets = secrets;
    }

    /** Where a call goes, with the key opened. */
    public AiEndpoint endpoint(AiConnection connection) {
        String key = null;
        if (connection.hasApiKey()) {
            key = secrets.open(connection.getApiKey());
            if (key == null) {
                throw new AiProviderException(KEY_UNREADABLE);
            }
        }
        return new AiEndpoint(connection.getDriver(), connection.getBaseUrl(), key, connection.getModel());
    }

    /** Where a call goes with a key the admin just typed. */
    public static AiEndpoint endpoint(AiConnection connection, String plainKey) {
        return new AiEndpoint(connection.getDriver(), connection.getBaseUrl(), plainKey, connection.getModel());
    }

    /** The admin page's row: never the key, only whether one is saved. */
    public static Map<String, Object> adminRow(AiConnection connection) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", connection.getId());
        row.put("name", connection.getName());
        row.put("driver", connection.getDriver());
        row.put("base_url", connection.getBaseUrl());
        row.put("model", connection.getModel());
        row.put("is_active", connection.isActive());
        row.put("api_key_set", connection.hasApiKey());
        return row;
    }

    /** A key field posted back as the mask (or a masked preview such as {@code sk-****}). */
    public static boolean isMasked(String value) {
        return value != null && !value.isEmpty() && MASKED.matcher(value).matches();
    }

    /**
     * Whether a saved key would go to a different server than it was saved for: scheme, host and
     * port. A key is never sent to a new server unless the admin types it again, so an admin who
     * cannot read the key cannot redirect it somewhere they can.
     */
    public static boolean movesKey(String from, String to) {
        return !origin(from).equals(origin(to));
    }

    private static String origin(String url) {
        try {
            URI uri = URI.create(url == null ? "" : url.trim());
            return (String.valueOf(uri.getScheme()) + "://" + String.valueOf(uri.getHost()) + ":" + uri.getPort())
                    .toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException invalid) {
            return "invalid:" + url;
        }
    }

    /** An http or https URL with a host. */
    public static boolean isHttpUrl(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getHost() != null && uri.getScheme() != null
                    && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
