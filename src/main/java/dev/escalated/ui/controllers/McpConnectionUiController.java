package dev.escalated.ui.controllers;

import dev.escalated.mcp.McpSettings;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.ApiToken;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ApiTokenRepository;
import dev.escalated.services.ApiTokenService;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ResponseStatusException;

/**
 * Agent, Connect an AI assistant ({@code Escalated/Agent/ConnectAiAssistant}; docs/mcp.md): the MCP
 * URL, the agent's own MCP tokens, making one and revoking one. Every route answers 404 until an admin
 * turns MCP on. The tokens belong to the agent, carry the {@code agent} ability and kind {@code mcp},
 * and work only on the MCP endpoint.
 */
@Controller
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX + "/agent/ai-assistants")
public class McpConnectionUiController {

    public static final int NAME_MAX = 64;

    private final EscalatedUiRenderer renderer;
    private final Inertia inertia;
    private final UiRoutes routes;
    private final McpSettings settings;
    private final ApiTokenService tokenService;
    private final ApiTokenRepository tokens;
    private final AgentProfileRepository agents;

    public McpConnectionUiController(EscalatedUiRenderer renderer, Inertia inertia, UiRoutes routes,
                                     McpSettings settings, ApiTokenService tokenService, ApiTokenRepository tokens,
                                     AgentProfileRepository agents) {
        this.renderer = renderer;
        this.inertia = inertia;
        this.routes = routes;
        this.settings = settings;
        this.tokenService = tokenService;
        this.tokens = tokens;
        this.agents = agents;
    }

    @GetMapping
    public Object index(Authentication authentication) {
        requireEnabled();
        AgentProfile agent = agent(authentication);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("mcp_url", settings.endpointUrl());
        props.put("tokens", ownTokens(agent).stream().map(McpConnectionUiController::present).toList());
        props.put("create_url", routes.url("escalated.agent.mcp.tokens.store"));
        props.put("revoke_url_template", routes.url("escalated.agent.mcp.tokens.destroy", "__ID__"));
        Map<String, Object> flags = new LinkedHashMap<>();
        flags.put("allow_customer_replies", settings.allowCustomerReplies());
        flags.put("allow_ticket_updates", settings.allowTicketUpdates());
        props.put("settings", flags);
        return renderer.render("Escalated/Agent/ConnectAiAssistant", props);
    }

    @PostMapping("/tokens")
    public ResponseEntity<Map<String, Object>> store(HttpServletRequest request, Authentication authentication) {
        requireEnabled();
        AgentProfile agent = agent(authentication);
        Object given = UiInput.of(request).raw("name");
        String error = null;
        if (given == null || (given instanceof String text && text.isEmpty())) {
            error = "The name field is required.";
        } else if (!(given instanceof String)) {
            error = "The name field must be a string.";
        } else if (((String) given).codePointCount(0, ((String) given).length()) > NAME_MAX) {
            error = "The name field must not be greater than " + NAME_MAX + " characters.";
        } else if (((String) given).isBlank()) {
            error = "The name field format is invalid.";
        }
        if (error != null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", error);
            body.put("errors", Map.of("name", List.of(error)));
            return ResponseEntity.unprocessableEntity().contentType(MediaType.APPLICATION_JSON).body(body);
        }
        Map<String, Object> created = tokenService.createToken(
                McpSettings.TOKEN_NAME_PREFIX + ((String) given).trim(), agent.getId(), "[\"agent\"]", null,
                McpSettings.TOKEN_KIND);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", present((ApiToken) created.get("token")));
        body.put("plain_text_token", created.get("plainTextToken"));
        body.put("mcp_url", settings.endpointUrl());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_JSON).body(body);
    }

    /** Another agent's token, or one that is not an MCP token, is a 404. */
    @DeleteMapping("/tokens/{token}")
    public ResponseEntity<?> destroy(@PathVariable("token") String id, HttpServletRequest request,
                                     Authentication authentication) {
        requireEnabled();
        AgentProfile agent = agent(authentication);
        Long tokenId = id.matches("[0-9]{1,18}") ? Long.valueOf(id) : null;
        ApiToken token = tokenId == null ? null : ownTokens(agent).stream()
                .filter(candidate -> Objects.equals(candidate.getId(), tokenId)).findFirst().orElse(null);
        if (token == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        tokens.delete(token);
        String accept = request.getHeader("Accept");
        boolean wantsJson = accept != null && accept.contains("json") && request.getHeader("X-Inertia") == null;
        if (wantsJson) {
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(Map.of("message", "Token revoked."));
        }
        return inertia.back(routes.url("escalated.agent.mcp.index"));
    }

    private void requireEnabled() {
        if (!settings.enabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    private AgentProfile agent(Authentication authentication) {
        return agents.findByEmail(authentication.getName())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private List<ApiToken> ownTokens(AgentProfile agent) {
        return tokens.findByAgentIdOrderByCreatedAtDesc(agent.getId()).stream()
                .filter(token -> McpSettings.TOKEN_KIND.equals(token.getKind()))
                .toList();
    }

    static Map<String, Object> present(ApiToken token) {
        String name = token.getName();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", token.getId());
        row.put("name", name != null && name.startsWith(McpSettings.TOKEN_NAME_PREFIX)
                ? name.substring(McpSettings.TOKEN_NAME_PREFIX.length()) : name);
        row.put("created_at", iso(token.getCreatedAt()));
        row.put("last_used_at", iso(token.getLastUsedAt()));
        row.put("expires_at", iso(token.getExpiresAt()));
        return row;
    }

    private static String iso(Instant instant) {
        return instant == null ? null : instant.toString();
    }
}
