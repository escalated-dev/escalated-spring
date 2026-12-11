package dev.escalated.ui;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.plugins.PluginRegistry;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.security.AccessControl;
import dev.escalated.security.AccessFeatures;
import dev.escalated.security.EscalatedAuthorization;
import dev.escalated.services.SettingsService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What every page receives, as Laravel shares it.
 *
 * <ul>
 *   <li>{@code auth.user}: {@code {id, name, email}} of the signed-in user, or null. The id is
 *       the agent profile's (what assignment and the "mine" filters take); a user with no agent
 *       profile has none. Never more than those three fields.
 *   <li>{@code flash}: {@code success} and {@code error}, once.
 *   <li>{@code errors}: the last write's validation errors, field to first message, once.
 *   <li>{@code escalated}: {@code prefix}, {@code is_agent}, {@code is_admin},
 *       {@code permissions}, {@code features}, {@code broadcasting}, {@code agent_type} and the
 *       knowledge base and guest ticket switches, as {@code EscalatedServiceProvider::shareInertiaData};
 *       and {@code plugins}, the active plugins' {@code menuItems}, {@code pageComponents} and
 *       {@code dashboardWidgets} ({@code {}} when none is active).
 * </ul>
 */
public class EscalatedSharedProps implements InertiaSharedProps {

    private final EscalatedAuthorization authorization;
    private final AgentProfileRepository agents;
    private final SettingsService settings;
    private final EscalatedProperties properties;
    private final TransactionTemplate readOnly;
    private final PluginRegistry plugins;
    private AccessFeatures accessFeatures;
    private AccessControl accessControl;
    private dev.escalated.services.TwoFactorService twoFactor;
    private dev.escalated.services.AgentPanelService agentPanel;
    private EscalatedEmbed embed;
    private AdminNavigation navigation;
    private UiRoutes routes;
    private dev.escalated.mcp.McpSettings mcp;

    public EscalatedSharedProps(
            EscalatedAuthorization authorization,
            AgentProfileRepository agents,
            SettingsService settings,
            EscalatedProperties properties,
            TransactionTemplate readOnly) {
        this(authorization, agents, settings, properties, readOnly, null);
    }

    /** As above, sharing the active plugins' menus, slots and widgets as {@code escalated.plugins}. */
    public EscalatedSharedProps(
            EscalatedAuthorization authorization,
            AgentProfileRepository agents,
            SettingsService settings,
            EscalatedProperties properties,
            TransactionTemplate readOnly,
            PluginRegistry plugins) {
        this.authorization = authorization;
        this.agents = agents;
        this.settings = settings;
        this.properties = properties;
        this.readOnly = readOnly;
        this.plugins = plugins;
    }

    /**
     * Shares the access switches as {@code escalated.features.*} and the user's permissions under
     * roles and permissions (ADR 2026-10-29-configurable-access-features). Without it the switches
     * are shared as off.
     */
    public EscalatedSharedProps withAccess(AccessFeatures features, AccessControl control) {
        this.accessFeatures = features;
        this.accessControl = control;
        return this;
    }

    /**
     * Shares the agent panel's data with staff (ADR 2026-11-05-agent-panel-data):
     * {@code escalated.agent_status}, {@code escalated.agent_statuses} and, while the feed is on,
     * {@code escalated.notifications.unread_count}.
     */
    public EscalatedSharedProps withAgentPanel(dev.escalated.services.AgentPanelService panel) {
        this.agentPanel = panel;
        return this;
    }

    /**
     * While the admin is embedded in the host's admin panel (ADR 2026-11-05-embeddable-admin),
     * shares {@code escalated.embed} and {@code escalated.navigation} on every page, and points the
     * plugins' admin menu items under the embed prefix. Nothing is added while embedding is off.
     */
    public EscalatedSharedProps withEmbed(EscalatedEmbed embed, AdminNavigation navigation, UiRoutes routes) {
        this.embed = embed;
        this.navigation = navigation;
        this.routes = routes;
        return this;
    }

    /**
     * Shares {@code escalated.mcp_connect_url}, the agent's Connect an AI assistant page, with agents
     * while an admin has the MCP server on (docs/mcp.md).
     */
    public EscalatedSharedProps withMcp(dev.escalated.mcp.McpSettings settings) {
        this.mcp = settings;
        return this;
    }

    /** Shares {@code escalated.two_factor_required}: whether the signed-in staff user must enrol. */
    public EscalatedSharedProps withTwoFactor(dev.escalated.services.TwoFactorService service) {
        this.twoFactor = service;
        return this;
    }

    @Override
    public Map<String, Object> share(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        boolean signedIn = authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken);
        Optional<AgentProfile> profile = signedIn ? agents.findByEmail(authentication.getName()) : Optional.empty();
        boolean isAdmin = signedIn && authorization.isAdmin(authentication);
        boolean isAgent = signedIn && authorization.isAgent(authentication);
        List<String> permissions = accessControl != null
                ? accessControl.shared(signedIn ? authentication : null, isAdmin || isAgent)
                : (isAdmin || isAgent ? List.of("*") : List.of());

        // Reading the token makes Spring Security write the XSRF-TOKEN cookie Inertia's client sends back.
        if (request.getAttribute(CsrfToken.class.getName()) instanceof CsrfToken token) {
            token.getToken();
        }

        Map<String, Object> shared = new LinkedHashMap<>();
        Map<String, Object> auth = new LinkedHashMap<>();
        auth.put("user", signedIn ? user(authentication, profile.orElse(null)) : null);
        shared.put("auth", auth);

        Map<String, Object> flash = Inertia.pull(request, Inertia.FLASH_SESSION_KEY);
        Map<String, Object> flashProp = new LinkedHashMap<>();
        flashProp.put("success", flash.get("success"));
        flashProp.put("error", flash.get("error"));
        flash.forEach(flashProp::putIfAbsent);
        shared.put("flash", flashProp);
        shared.put("errors", Inertia.pull(request, Inertia.ERRORS_SESSION_KEY));

        Map<String, Object> escalated = new LinkedHashMap<>();
        escalated.put("prefix", UiRoutes.PREFIX.substring(1));
        escalated.put("broadcasting", Map.of("channel_prefix", ""));
        escalated.put("is_agent", isAgent);
        escalated.put("is_admin", isAdmin);
        escalated.put("permissions", permissions);
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("newsletters", properties.getNewsletters().isEnabled());
        if (accessFeatures != null) {
            features.putAll(accessFeatures.shared());
        } else {
            features.put(AccessFeatures.ROLES_PERMISSIONS, false);
            features.put(AccessFeatures.TWO_FACTOR, false);
            features.put(AccessFeatures.SSO, false);
        }
        escalated.put("features", features);
        escalated.put("two_factor_required", twoFactor != null && (isAdmin || isAgent) && twoFactor.required());
        escalated.put("guest_tickets_enabled", setting("guest_tickets_enabled", true));
        escalated.put("show_powered_by", setting("show_powered_by", true));
        escalated.put("knowledge_base_enabled", properties.getKnowledgeBase().isEnabled());
        escalated.put("knowledge_base_public", setting("knowledge_base_public", true));
        escalated.put("knowledge_base_feedback_enabled", setting("knowledge_base_feedback_enabled", true));
        if (signedIn) {
            escalated.put("agent_type", "full");
        }
        if (mcp != null && routes != null && isAgent && mcp.enabled()) {
            escalated.put("mcp_connect_url", routes.url("escalated.agent.mcp.index"));
        }
        if (agentPanel != null && (isAgent || isAdmin) && profile.isPresent()) {
            try {
                Long agentId = profile.get().getId();
                escalated.put("agent_status", agentPanel.status(agentId));
                escalated.put("agent_statuses", dev.escalated.services.AgentPanelService.STATUSES);
                if (agentPanel.notificationsEnabled()) {
                    escalated.put("notifications", Map.of("unread_count", agentPanel.unreadCount(agentId)));
                }
            } catch (RuntimeException unavailable) {
                // The agent panel tables may not be migrated yet.
            }
        }
        Map<String, Object> extensions = plugins == null ? Map.of() : plugins.uiExtensions(signedIn ? authentication : null);
        if (embed != null && embed.enabled()) {
            movePluginMenu(extensions);
            escalated.put("embed", embed.prop(request, routes));
            escalated.put("navigation", navigation.adminNavigation(signedIn ? authentication : null, request));
        }
        escalated.put("plugins", extensions);
        shared.put("escalated", escalated);
        return shared;
    }

    @SuppressWarnings("unchecked")
    private void movePluginMenu(Map<String, Object> extensions) {
        if (extensions.get("menuItems") instanceof List<?> items) {
            for (Object item : items) {
                if (item instanceof Map<?, ?> map && map.get("route") instanceof String url) {
                    ((Map<String, Object>) map).put("route", embed.toEmbedded(url));
                }
            }
        }
    }

    private static Map<String, Object> user(Authentication authentication, AgentProfile profile) {
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("id", profile == null ? null : profile.getId());
        user.put("name", profile != null && profile.getName() != null && !profile.getName().isBlank()
                ? profile.getName()
                : authentication.getName());
        user.put("email", profile != null && profile.getEmail() != null ? profile.getEmail() : authentication.getName());
        return user;
    }

    private boolean setting(String key, boolean fallback) {
        try {
            return settings.get(key).map(value -> "1".equals(value) || "true".equalsIgnoreCase(value)).orElse(fallback);
        } catch (RuntimeException unavailable) {
            return fallback;
        }
    }
}
