package dev.escalated.controllers.api;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.mcp.McpServer;
import dev.escalated.models.ApiToken;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.ExtensionService;
import dev.escalated.services.ratelimit.GuestRateLimitStore;
import dev.escalated.services.ratelimit.InMemoryGuestRateLimitStore;
import dev.escalated.ui.UiInput;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

@RestController
@RequestMapping("/escalated/api/v1")
public class ExtensionAuthController {
    private final EscalatedProperties properties;
    private final ExtensionService extensions;
    private final ApiTokenService tokens;
    private final GuestRateLimitStore limits;

    public ExtensionAuthController(EscalatedProperties properties, ExtensionService extensions,
                                   ApiTokenService tokens, ObjectProvider<GuestRateLimitStore> limits) {
        this.properties = properties;
        this.extensions = extensions;
        this.tokens = tokens;
        this.limits = limits.getIfAvailable(InMemoryGuestRateLimitStore::new);
    }

    private ResponseEntity<?> limit(HttpServletRequest request, HttpServletResponse response, String scope, int max) {
        var hit = limits.increment("extension:" + scope + ":" + request.getRemoteAddr(), Duration.ofMinutes(1));
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-RateLimit-Limit", String.valueOf(max));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, max - hit.count())));
        if (hit.count() <= max) {
            return null;
        }
        long retry = Math.max(1, (hit.resetsIn().toMillis() + 999) / 1000);
        return ResponseEntity.status(429).header("Retry-After", String.valueOf(retry))
                .body(Map.of("message", "Too many requests.", "retry_after", retry));
    }

    ResponseEntity<?> validate(HttpServletRequest request, HttpServletResponse response) {
        var limited = limit(request, response, "validate", 60);
        if (limited != null) {
            return limited;
        }
        var token = extensions.current(request.getHeader("Authorization"));
        if (token == null) {
            return ResponseEntity.status(401).body(Map.of("message", "Unauthenticated."));
        }
        var owner = token.getAgent();
        var abilities = dev.escalated.security.EscalatedAuthorization.abilitiesOf(token.getAbilities());
        boolean all = abilities.contains("*");
        var data = new LinkedHashMap<String, Object>();
        data.put("user", Map.of("id", owner.getId(), "name", owner.getName(), "email", owner.getEmail()));
        data.put("abilities", abilities);
        data.put("is_agent", all || abilities.contains("agent"));
        data.put("is_admin", owner.isAdmin() && (all || abilities.contains("admin")));
        data.put("token_name", token.getName());
        data.put("expires_at", token.getExpiresAt());
        return ResponseEntity.ok(data);
    }

    @GetMapping("/meta")
    public ResponseEntity<?> meta(HttpServletRequest request, HttpServletResponse response) {
        response.addHeader("Vary", "Authorization");
        var limited = limit(request, response, "meta", 60);
        if (limited != null) {
            return limited;
        }
        boolean enabled = properties.getUi().isEnabled();
        String path = ServletUriComponentsBuilder.fromContextPath(request).build().toUriString() + "/escalated/agent/";
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("backend", "spring");
        info.put("api_version", "1.0");
        var features = new java.util.ArrayList<>(List.of("auth.revoke", "macros", "canned_responses",
                "tickets.macro", "tickets.open_filter", "tickets.last_customer_reply_at", "tickets.updated_since",
                "tickets.create"));
        if (enabled) {
            features.add("auth.exchange");
        }
        info.put("features", features);
        info.put("connect_url", enabled ? path + "connect-extension" : null);
        info.put("web_url_template", path + "tickets/{reference}");
        if (extensions.current(request.getHeader("Authorization")) != null) {
            info.put("backend_version", McpServer.version());
        }
        return ResponseEntity.ok(info);
    }

    @PostMapping("/auth/exchange")
    public ResponseEntity<?> exchange(HttpServletRequest request, HttpServletResponse response) {
        if (!properties.getUi().isEnabled()) {
            return ResponseEntity.notFound().build();
        }
        var limited = limit(request, response, "exchange", 10);
        if (limited != null) {
            return limited;
        }
        var input = UiInput.of(request);
        if (!(input.raw("code") instanceof String code) || code.isEmpty()
                || !(input.raw("code_verifier") instanceof String verifier) || verifier.isEmpty()
                || !(input.raw("redirect_uri") instanceof String uri) || uri.isEmpty()) {
            return ResponseEntity.status(422).body(Map.of("message", "A code, verifier and redirect URI are required."));
        }
        var result = extensions.exchange(code, verifier, uri);
        return result == null ? ResponseEntity.badRequest().body(Map.of("message", "Invalid or expired code."))
                : ResponseEntity.ok(result);
    }

    @PostMapping("/auth/revoke")
    public ResponseEntity<?> revoke(HttpServletRequest request, HttpServletResponse response) {
        var limited = limit(request, response, "revoke", 60);
        if (limited != null) {
            return limited;
        }
        ApiToken token = extensions.current(request.getHeader("Authorization"));
        if (token == null) {
            return ResponseEntity.status(401).body(Map.of("message", "Unauthenticated."));
        }
        tokens.delete(token.getId());
        return ResponseEntity.noContent().build();
    }
}
