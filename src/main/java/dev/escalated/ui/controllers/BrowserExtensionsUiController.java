package dev.escalated.ui.controllers;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.ApiToken;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.ExtensionService;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ResponseStatusException;

@Controller
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX + "/agent")
public class BrowserExtensionsUiController {
    private static final String CONNECT = "/connect-extension";
    private static final String LIST = "/browser-extensions";
    private final ExtensionService extensions;
    private final AgentProfileRepository agents;
    private final ApiTokenService tokens;
    private final EscalatedUiRenderer renderer;

    public BrowserExtensionsUiController(ExtensionService extensions, AgentProfileRepository agents,
                                         ApiTokenService tokens, EscalatedUiRenderer renderer) {
        this.extensions = extensions;
        this.agents = agents;
        this.tokens = tokens;
        this.renderer = renderer;
    }

    private AgentProfile agent(Authentication auth) {
        return agents.findByEmail(auth.getName()).filter(ExtensionService::staff)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    @GetMapping(CONNECT)
    public Object show(HttpServletRequest request, Authentication auth) {
        return consent(request, agent(auth), null);
    }

    @PostMapping(CONNECT + "/approve")
    public Object approve(HttpServletRequest request, Authentication auth) {
        return consent(request, agent(auth), true);
    }

    @PostMapping(CONNECT + "/deny")
    public Object deny(HttpServletRequest request, Authentication auth) {
        return consent(request, agent(auth), false);
    }

    private Object consent(HttpServletRequest request, AgentProfile owner, Boolean approve) {
        UiInput input = UiInput.of(request);
        if (!(input.raw("redirect_uri") instanceof String uri) || !uri.matches("https://[a-p]{32}\\.chromiumapp\\.org/")) {
            return ResponseEntity.badRequest().body("Invalid extension callback.");
        }
        String state = input.raw("state") instanceof String value ? value : "";
        if (state.isEmpty() || !(input.raw("code_challenge") instanceof String challenge)
                || !challenge.matches("[a-zA-Z0-9_-]{43}") || !"S256".equals(input.raw("code_challenge_method"))) {
            return finish(request, uri, "error=invalid_request", state);
        }
        String raw = input.raw("client_name") instanceof String value ? value : "";
        String name = raw.substring(0, raw.offsetByCodePoints(0, Math.min(64, raw.codePointCount(0, raw.length()))));
        if (approve == null) {
            String path = request.getContextPath() + UiRoutes.PREFIX + "/agent" + CONNECT;
            return renderer.render("Escalated/Agent/ConnectExtension", Map.of(
                    "extension_id", uri.substring(8, 40), "origin_host", URI.create(uri).getHost(),
                    "client_name", name, "approve_url", path + "/approve", "deny_url", path + "/deny",
                    "params", Map.of("redirect_uri", uri, "state", state, "client_name", name,
                            "code_challenge_method", "S256", "code_challenge", challenge)));
        }
        String result = approve ? "code=" + extensions.issue(owner, uri, challenge, name) : "error=access_denied";
        return finish(request, uri, result, state);
    }

    private ResponseEntity<Void> finish(HttpServletRequest request, String uri, String result, String state) {
        String target = uri + "?" + result + (state.isEmpty() ? "" : "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8));
        if (request.getHeader("X-Inertia") != null) {
            return ResponseEntity.status(409).header(Inertia.LOCATION_HEADER, target).build();
        }
        return ResponseEntity.status(302).location(URI.create(target)).build();
    }

    private List<ApiToken> own(Authentication auth) {
        return tokens.findByAgent(agent(auth).getId()).stream().filter(t -> ExtensionService.KIND.equals(t.getKind())).toList();
    }

    @GetMapping(LIST)
    public Object index(HttpServletRequest request, Authentication auth) {
        var rows = own(auth).stream().map(token -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", token.getId());
            row.put("name", token.getName());
            row.put("extension_id", token.getExtensionId());
            row.put("created_at", token.getCreatedAt());
            row.put("last_used_at", token.getLastUsedAt());
            row.put("expires_at", token.getExpiresAt());
            return row;
        }).toList();
        return renderer.render("Escalated/Agent/BrowserExtensions", Map.of("tokens", rows,
                "revoke_url_template", request.getContextPath() + UiRoutes.PREFIX + "/agent" + LIST + "/__ID__"));
    }

    @DeleteMapping(LIST + "/{id}")
    public ResponseEntity<Void> destroy(HttpServletRequest request, Authentication auth, @PathVariable Long id) {
        if (own(auth).stream().noneMatch(t -> id.equals(t.getId()))) {
            return ResponseEntity.notFound().build();
        }
        tokens.delete(id);
        return ResponseEntity.status(303).location(URI.create(request.getContextPath() + UiRoutes.PREFIX + "/agent" + LIST)).build();
    }
}
