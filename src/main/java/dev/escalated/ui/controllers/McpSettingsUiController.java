package dev.escalated.ui.controllers;

import dev.escalated.mcp.McpSettings;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * Admin, Settings, MCP server ({@code Escalated/Admin/Settings/Mcp}; docs/mcp.md): turns the MCP
 * server on and decides whether assistants may reply to customers and change tickets.
 */
@Controller
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX + "/admin/settings/mcp")
public class McpSettingsUiController {

    private static final List<String> KEYS =
            List.of(McpSettings.ENABLED, McpSettings.ALLOW_CUSTOMER_REPLIES, McpSettings.ALLOW_TICKET_UPDATES);

    private final EscalatedUiRenderer renderer;
    private final Inertia inertia;
    private final UiRoutes routes;
    private final McpSettings settings;

    public McpSettingsUiController(EscalatedUiRenderer renderer, Inertia inertia, UiRoutes routes,
                                   McpSettings settings) {
        this.renderer = renderer;
        this.inertia = inertia;
        this.routes = routes;
        this.settings = settings;
    }

    @GetMapping
    public Object index() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("settings", settings.all());
        props.put("mcp_url", settings.endpointUrl());
        props.put("connect_url", routes.url("escalated.agent.mcp.index"));
        props.put("update_url", routes.url("escalated.admin.settings.mcp.update"));
        return renderer.render("Escalated/Admin/Settings/Mcp", props);
    }

    @PostMapping
    public ResponseEntity<Void> update(HttpServletRequest request) {
        UiInput input = UiInput.of(request);
        Map<String, List<String>> errors = new LinkedHashMap<>();
        Map<String, Boolean> values = new LinkedHashMap<>();
        for (String key : KEYS) {
            Boolean value = bool(input.raw(key));
            String label = key.replace('_', ' ');
            if (!input.has(key) || input.raw(key) == null || "".equals(input.raw(key))) {
                errors.put(key, List.of("The " + label + " field is required."));
            } else if (value == null) {
                errors.put(key, List.of("The " + label + " field must be true or false."));
            } else {
                values.put(key, value);
            }
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        values.forEach(settings::save);
        inertia.flash("success", "MCP settings updated.");
        return inertia.back(routes.url("escalated.admin.settings.mcp"));
    }

    /** Laravel's boolean rule: true, false, 1, 0, "1", "0". */
    static Boolean bool(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number && (number.intValue() == 0 || number.intValue() == 1)
                && number.doubleValue() == number.intValue()) {
            return number.intValue() == 1;
        }
        if (value instanceof String text) {
            return switch (text) {
                case "1", "true" -> true;
                case "0", "false" -> false;
                default -> null;
            };
        }
        return null;
    }
}
