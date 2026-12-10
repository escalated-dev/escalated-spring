package dev.escalated.ui.controllers;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.AiConnection;
import dev.escalated.models.AiRequest;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.AiConnectionRepository;
import dev.escalated.repositories.AiRequestRepository;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.services.ai.AiConnections;
import dev.escalated.services.ai.AiDrivers;
import dev.escalated.services.ai.AiEndpoint;
import dev.escalated.services.ai.AiProviderException;
import dev.escalated.services.ai.AiResult;
import dev.escalated.services.ai.AiSecrets;
import dev.escalated.services.ai.AiSettings;
import dev.escalated.ui.EscalatedUiRenderer;
import dev.escalated.ui.Inertia;
import dev.escalated.ui.UiInput;
import dev.escalated.ui.UiPresenter;
import dev.escalated.ui.UiRoutes;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Admin, Settings, AI assist ({@code Admin/Settings/AiAssist}, docs/ai-assist.md), escalated-laravel's
 * {@code AiAssistSettingsController}: the settings, the provider connections, "Test connection",
 * "Fetch models" and the usage log.
 *
 * <p>API keys go in and never come out: the page sees {@code api_key_set} only, and a blank (or
 * masked) key on edit keeps the saved one.
 */
@Controller
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
@RequestMapping(UiRoutes.PREFIX + "/admin/settings/ai")
public class AdminAiAssistUiController {

    public static final int USAGE_LIMIT = 100;

    static final String PAGE = UiRoutes.PREFIX + "/admin/settings/ai";
    static final String KEY_AGAIN = "Enter the API key again when you change the server it is sent to.";
    static final String KEY_NOT_DURABLE = "Set escalated.guest-access.secret before saving an API key."
            + " Without it the key is encrypted with a key that changes on every restart, and could not be read again.";

    private final EscalatedUiRenderer renderer;
    private final Inertia inertia;
    private final AiSettings settings;
    private final AiDrivers drivers;
    private final AiConnections connectionKeys;
    private final AiSecrets secrets;
    private final AiConnectionRepository connections;
    private final AiRequestRepository requests;
    private final AgentProfileRepository agents;

    public AdminAiAssistUiController(EscalatedUiRenderer renderer, Inertia inertia, AiSettings settings,
                                     AiDrivers drivers, AiConnections connectionKeys, AiSecrets secrets,
                                     AiConnectionRepository connections, AiRequestRepository requests,
                                     AgentProfileRepository agents) {
        this.renderer = renderer;
        this.inertia = inertia;
        this.settings = settings;
        this.drivers = drivers;
        this.connectionKeys = connectionKeys;
        this.secrets = secrets;
        this.connections = connections;
        this.requests = requests;
        this.agents = agents;
    }

    @GetMapping
    public Object index() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("settings", settings.all());
        props.put("connections", connections.findAllByOrderByIdAsc().stream().map(AiConnections::adminRow).toList());
        props.put("drivers", AiConnection.DRIVERS);
        props.put("usage", usageRows());
        return renderer.render("Escalated/Admin/Settings/AiAssist", props);
    }

    @PostMapping
    public ResponseEntity<Void> update(HttpServletRequest request) {
        UiInput input = UiInput.of(request);
        Map<String, List<String>> errors = new LinkedHashMap<>();
        Map<String, Object> values = new LinkedHashMap<>();

        for (String key : AiSettings.BOOLEANS) {
            if (input.has(key)) {
                Boolean flag = bool(input.raw(key));
                if (flag == null) {
                    errors.put(key, List.of("The " + label(key) + " field must be true or false."));
                } else {
                    values.put(key, flag);
                }
            }
        }
        if (input.has("ai_default_connection_id")) {
            try {
                values.put("ai_default_connection_id", input.longValue("ai_default_connection_id"));
            } catch (ValidationFailedException notANumber) {
                errors.putAll(notANumber.getErrors());
            }
        }
        if (input.has("ai_instructions")) {
            Object raw = input.raw("ai_instructions");
            String instructions = raw == null ? "" : String.valueOf(raw);
            if (instructions.codePointCount(0, instructions.length()) > 5000) {
                errors.put("ai_instructions", List.of("The ai instructions field must not be greater than 5000 characters."));
            } else {
                values.put("ai_instructions", instructions.trim());
            }
        }
        integer(input, "ai_max_output_tokens", 50, 32000, values, errors);
        integer(input, "ai_requests_per_minute", 1, 600, values, errors);
        if (input.has("ai_temperature")) {
            Double temperature = number(input.raw("ai_temperature"));
            if (temperature == null) {
                errors.put("ai_temperature", List.of("The ai temperature field must be a number."));
            } else if (temperature < 0 || temperature > 2) {
                errors.put("ai_temperature", List.of("The ai temperature field must be between 0 and 2."));
            } else {
                values.put("ai_temperature", temperature);
            }
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }

        Object chosen = values.get("ai_default_connection_id");
        if (chosen instanceof Long id && !connections.existsById(id)) {
            throw UiInput.invalid("ai_default_connection_id", "Choose one of the connections below.");
        }
        if (Boolean.TRUE.equals(values.get("ai_enabled")) && !connections.existsByActiveTrue()) {
            throw UiInput.invalid("ai_enabled", "Add an active connection before turning AI assist on.");
        }

        settings.save(values);
        inertia.flash("success", "AI assist settings updated.");
        return inertia.back(PAGE);
    }

    @PostMapping("/connections")
    public ResponseEntity<Void> storeConnection(HttpServletRequest request) {
        UiInput input = UiInput.of(request);
        AiConnection connection = new AiConnection();
        fill(connection, input);
        String key = keyFrom(input);
        if (!key.isEmpty()) {
            connection.setApiKey(seal(key));
        }
        connections.save(connection);
        inertia.flash("success", "Connection added.");
        return inertia.back(PAGE);
    }

    @PutMapping("/connections/{id}")
    public ResponseEntity<Void> updateConnection(@PathVariable("id") Long id, HttpServletRequest request) {
        AiConnection connection = connections.findById(id).orElse(null);
        if (connection == null) {
            return ResponseEntity.notFound().build();
        }
        UiInput input = UiInput.of(request);
        String savedBaseUrl = connection.getBaseUrl();
        fill(connection, input);

        String key = keyFrom(input);
        if (input.bool("clear_api_key", false)) {
            connection.setApiKey(null);
        } else if (!key.isEmpty()) {
            connection.setApiKey(seal(key));
        } else if (connection.hasApiKey() && AiConnections.movesKey(savedBaseUrl, connection.getBaseUrl())) {
            throw UiInput.invalid("api_key", KEY_AGAIN);
        }
        connections.save(connection);
        inertia.flash("success", "Connection updated.");
        return inertia.back(PAGE);
    }

    @DeleteMapping("/connections/{id}")
    public ResponseEntity<Void> destroyConnection(@PathVariable("id") Long id) {
        AiConnection connection = connections.findById(id).orElse(null);
        if (connection == null) {
            return ResponseEntity.notFound().build();
        }
        if (id.equals(settings.get("ai_default_connection_id"))) {
            Map<String, Object> cleared = new HashMap<>();
            cleared.put("ai_default_connection_id", null);
            settings.save(cleared);
        }
        connections.delete(connection);
        inertia.flash("success", "Connection deleted.");
        return inertia.back(PAGE);
    }

    /**
     * Sends a one-line prompt. Takes a saved connection ({@code connection_id}), the form's unsaved
     * fields, or both (a blank key then uses the saved one). A provider error is {@code ok: false}.
     */
    @PostMapping("/test")
    @ResponseBody
    public ResponseEntity<?> test(HttpServletRequest request) {
        Target target;
        try {
            target = target(UiInput.of(request), true);
        } catch (Refused refused) {
            return refused.response();
        }
        long started = System.nanoTime();
        AiResult result;
        try {
            AiEndpoint endpoint = target.endpoint(connectionKeys);
            result = drivers.forDriver(endpoint.driver()).complete(endpoint,
                    "You are checking that an API connection works. Answer with the single word OK.",
                    "Reply with OK.",
                    Math.max(16, Math.min(200, settings.integer("ai_max_output_tokens"))),
                    settings.decimal("ai_temperature"));
        } catch (AiProviderException e) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", false);
            body.put("message", e.getMessage());
            return ResponseEntity.ok(body);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("message", "Connected. The model answered in " + (System.nanoTime() - started) / 1_000_000 + " ms.");
        body.put("model", result.model() != null && !result.model().isEmpty() ? result.model() : target.connection.getModel());
        return ResponseEntity.ok(body);
    }

    /** GET {base}/models, for the "Fetch models" button. */
    @PostMapping("/models")
    @ResponseBody
    public ResponseEntity<?> models(HttpServletRequest request) {
        Target target;
        try {
            target = target(UiInput.of(request), false);
        } catch (Refused refused) {
            return refused.response();
        }
        try {
            AiEndpoint endpoint = target.endpoint(connectionKeys);
            return ResponseEntity.ok(Map.of("models", drivers.forDriver(endpoint.driver()).models(endpoint)));
        } catch (AiProviderException e) {
            return ResponseEntity.unprocessableEntity().body(Map.of("message", e.getMessage()));
        }
    }

    @GetMapping("/usage")
    @ResponseBody
    public Map<String, Object> usage() {
        return Map.of("data", usageRows());
    }

    /** The last 100 requests, newest first. Never the prompt or response text. */
    private List<Map<String, Object>> usageRows() {
        List<AiRequest> rows = requests.findTop100ByOrderByIdDesc();
        Set<Long> agentIds = new HashSet<>();
        Set<Long> connectionIds = new HashSet<>();
        for (AiRequest row : rows) {
            if (row.getAgentId() != null) {
                agentIds.add(row.getAgentId());
            }
            if (row.getConnectionId() != null) {
                connectionIds.add(row.getConnectionId());
            }
        }
        Map<Long, String> agentNames = new HashMap<>();
        for (AgentProfile agent : agents.findAllById(agentIds)) {
            agentNames.put(agent.getId(), agent.getName());
        }
        Map<Long, String> connectionNames = new HashMap<>();
        for (AiConnection connection : connections.findAllById(connectionIds)) {
            connectionNames.put(connection.getId(), connection.getName());
        }

        List<Map<String, Object>> usage = new ArrayList<>();
        for (AiRequest row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getId());
            item.put("created_at", UiPresenter.iso(row.getCreatedAt()));
            item.put("agent", row.getAgentId() == null ? null
                    : agentNames.getOrDefault(row.getAgentId(), "#" + row.getAgentId()));
            item.put("feature", row.getFeature());
            item.put("connection", row.getConnectionId() == null ? null : connectionNames.get(row.getConnectionId()));
            item.put("model", row.getModel());
            item.put("input_tokens", row.getInputTokens());
            item.put("output_tokens", row.getOutputTokens());
            item.put("duration_ms", row.getDurationMs());
            item.put("status", row.getStatus());
            item.put("error", row.getError());
            usage.add(item);
        }
        return usage;
    }

    /** Validates the connection form into {@code connection}; errors go back to the page. */
    private void fill(AiConnection connection, UiInput input) {
        Map<String, List<String>> errors = new LinkedHashMap<>();
        String name = input.string("name");
        if (name == null) {
            errors.put("name", List.of("The name field is required."));
        } else if (name.codePointCount(0, name.length()) > 100) {
            errors.put("name", List.of("The name field must not be greater than 100 characters."));
        }
        String driver = input.string("driver");
        if (driver == null) {
            errors.put("driver", List.of("The driver field is required."));
        } else if (!AiConnection.DRIVERS.contains(driver)) {
            errors.put("driver", List.of("The selected driver is invalid."));
        }
        String baseUrl = input.string("base_url");
        if (baseUrl == null) {
            errors.put("base_url", List.of("The base url field is required."));
        } else if (baseUrl.length() > 500) {
            errors.put("base_url", List.of("The base url field must not be greater than 500 characters."));
        } else if (!AiConnections.isHttpUrl(baseUrl)) {
            errors.put("base_url", List.of("The base url field must be a valid URL."));
        }
        Object rawKey = input.raw("api_key");
        if (rawKey != null && String.valueOf(rawKey).length() > 2000) {
            errors.put("api_key", List.of("The api key field must not be greater than 2000 characters."));
        }
        String model = input.string("model");
        if (model == null) {
            errors.put("model", List.of("The model field is required."));
        } else if (model.codePointCount(0, model.length()) > 200) {
            errors.put("model", List.of("The model field must not be greater than 200 characters."));
        }
        Boolean active = input.has("is_active") ? bool(input.raw("is_active")) : Boolean.TRUE;
        if (active == null) {
            errors.put("is_active", List.of("The is active field must be true or false."));
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        connection.setName(name);
        connection.setDriver(driver);
        connection.setBaseUrl(trimSlashes(baseUrl));
        connection.setModel(model);
        connection.setActive(active);
    }

    private String seal(String key) {
        if (!secrets.durable()) {
            throw UiInput.invalid("api_key", KEY_NOT_DURABLE);
        }
        return secrets.seal(key);
    }

    /** The key the admin typed, or "" for "keep the saved key". */
    private static String keyFrom(UiInput input) {
        Object raw = input.raw("api_key");
        String key = raw == null ? "" : String.valueOf(raw).trim();
        return AiConnections.isMasked(key) ? "" : key;
    }

    /** A connection for test or models: saved, unsaved, or saved with the form's changes. */
    private Target target(UiInput input, boolean requireModel) {
        Map<String, List<String>> errors = new LinkedHashMap<>();
        Long connectionId;
        try {
            connectionId = input.longValue("connection_id");
        } catch (ValidationFailedException notANumber) {
            throw new Refused(AgentAiAssistUiController.invalid(notANumber.getErrors()));
        }
        String driver = input.string("driver");
        String baseUrl = input.string("base_url");
        String model = input.string("model");
        if (connectionId == null && driver == null) {
            errors.put("driver", List.of("The driver field is required when connection id is not present."));
        } else if (driver != null && !AiConnection.DRIVERS.contains(driver)) {
            errors.put("driver", List.of("The selected driver is invalid."));
        }
        if (connectionId == null && baseUrl == null) {
            errors.put("base_url", List.of("The base url field is required when connection id is not present."));
        } else if (baseUrl != null && (baseUrl.length() > 500 || !AiConnections.isHttpUrl(baseUrl))) {
            errors.put("base_url", List.of("The base url field must be a valid URL."));
        }
        Object rawKey = input.raw("api_key");
        if (rawKey != null && String.valueOf(rawKey).length() > 2000) {
            errors.put("api_key", List.of("The api key field must not be greater than 2000 characters."));
        }
        if (requireModel && connectionId == null && model == null) {
            errors.put("model", List.of("The model field is required when connection id is not present."));
        } else if (model != null && model.codePointCount(0, model.length()) > 200) {
            errors.put("model", List.of("The model field must not be greater than 200 characters."));
        }
        if (!errors.isEmpty()) {
            throw new Refused(AgentAiAssistUiController.invalid(errors));
        }

        AiConnection saved = null;
        if (connectionId != null) {
            saved = connections.findById(connectionId).orElse(null);
            if (saved == null) {
                throw new Refused(ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Not found.")));
            }
        }
        AiConnection connection = new AiConnection();
        if (saved != null) {
            connection.setDriver(saved.getDriver());
            connection.setBaseUrl(saved.getBaseUrl());
            connection.setModel(saved.getModel());
            connection.setApiKey(saved.getApiKey());
        }
        if (driver != null) {
            connection.setDriver(driver);
        }
        if (baseUrl != null) {
            connection.setBaseUrl(trimSlashes(baseUrl));
        }
        if (model != null) {
            connection.setModel(model);
        }
        String key = keyFrom(input);
        if (key.isEmpty() && saved != null && saved.hasApiKey()
                && AiConnections.movesKey(saved.getBaseUrl(), connection.getBaseUrl())) {
            throw new Refused(ResponseEntity.unprocessableEntity().body(Map.of("message", KEY_AGAIN)));
        }
        if (requireModel && (connection.getModel() == null || connection.getModel().isBlank())) {
            throw new Refused(ResponseEntity.unprocessableEntity().body(Map.of("message", "Enter a model first.")));
        }
        return new Target(connection, key);
    }

    /** A connection to call, and a key typed in the form ("" to use the saved one). */
    private record Target(AiConnection connection, String typedKey) {
        AiEndpoint endpoint(AiConnections keys) {
            return typedKey.isEmpty() ? keys.endpoint(connection) : AiConnections.endpoint(connection, typedKey);
        }
    }

    /** An answer to give instead of calling the provider. */
    private static final class Refused extends RuntimeException {
        private final transient ResponseEntity<?> response;

        Refused(ResponseEntity<?> response) {
            super(null, null, false, false);
            this.response = response;
        }

        ResponseEntity<?> response() {
            return response;
        }
    }

    private static void integer(UiInput input, String key, int min, int max, Map<String, Object> values,
                                Map<String, List<String>> errors) {
        if (!input.has(key)) {
            return;
        }
        Double number = number(input.raw(key));
        if (number == null || number != Math.rint(number)) {
            errors.put(key, List.of("The " + label(key) + " field must be an integer."));
        } else if (number < min || number > max) {
            errors.put(key, List.of("The " + label(key) + " field must be between " + min + " and " + max + "."));
        } else {
            values.put(key, number.intValue());
        }
    }

    private static Double number(Object raw) {
        if (raw instanceof Number value) {
            return value.doubleValue();
        }
        if (raw == null || String.valueOf(raw).isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(raw).trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** Laravel's {@code boolean} rule: true, false, 1, 0, "1", "0"; null for anything else. */
    private static Boolean bool(Object raw) {
        if (raw instanceof Boolean flag) {
            return flag;
        }
        if (raw instanceof Number value) {
            int number = value.intValue();
            return number == 1 ? Boolean.TRUE : number == 0 ? Boolean.FALSE : null;
        }
        String text = raw == null ? "" : String.valueOf(raw).trim();
        return switch (text) {
            case "1", "true", "on" -> Boolean.TRUE;
            case "0", "false", "off", "" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static String label(String key) {
        return key.replace('_', ' ');
    }

    private static String trimSlashes(String url) {
        String trimmed = url;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
