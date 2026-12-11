package dev.escalated.mcp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One MCP tool (docs/mcp.md). Tools run as the agent who owns the token: ticket lookups go through
 * the ticket visibility scope the endpoint's security chain opens, and writes go through the same
 * services as the agent pages.
 */
public abstract class McpTool {

    public abstract String name();

    public abstract String title();

    public abstract String description();

    /** JSON Schema properties of the arguments object. */
    protected abstract Map<String, Object> properties();

    protected List<String> required() {
        return List.of();
    }

    /**
     * Checks the arguments and returns the ones the tool reads. Messages added to {@code errors}
     * fail the call with "Invalid arguments: ...".
     */
    public abstract Map<String, Object> validate(Map<String, Object> arguments, List<String> errors);

    /** Runs the tool with validated arguments; returns the structured result (a JSON object). */
    public abstract Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller);

    /** Hints only: clients must not rely on them. */
    public Map<String, Object> annotations() {
        Map<String, Object> hints = new LinkedHashMap<>();
        hints.put("readOnlyHint", true);
        hints.put("openWorldHint", false);
        return hints;
    }

    /** Whether the admin settings offer this tool. Off: not listed, and a call fails with disabledMessage(). */
    public boolean enabled() {
        return true;
    }

    public String disabledMessage() {
        return "The " + name() + " tool is turned off by your Escalated admin.";
    }

    /** The permission slugs a call with these arguments needs while roles and permissions is on. */
    public List<String> permissionsFor(Map<String, Object> arguments) {
        return List.of("ticket.view");
    }

    /** Whether tools/list shows the tool to an agent with these permissions. */
    public boolean visibleWith(Collection<String> granted) {
        return granted.containsAll(permissionsFor(Map.of()));
    }

    public Map<String, Object> definition() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties());
        schema.put("additionalProperties", false);
        if (!required().isEmpty()) {
            schema.put("required", required());
        }
        Map<String, Object> annotations = new LinkedHashMap<>();
        annotations.put("title", title());
        annotations.putAll(annotations());

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", name());
        definition.put("title", title());
        definition.put("description", description());
        definition.put("inputSchema", schema);
        definition.put("annotations", annotations);
        return definition;
    }

    // ---- Schema and validation helpers ------------------------------------------------------------

    protected static Map<String, Object> property(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return property;
    }

    protected static final String REFERENCE_DESCRIPTION = "The ticket reference, e.g. ESC-1042, or its numeric id.";

    /** A string argument: null when absent; an error when it is not a string or out of bounds. */
    protected static String string(Map<String, Object> arguments, String key, boolean required, int min, int max,
                                   Collection<String> allowed, List<String> errors) {
        Object value = arguments.get(key);
        String label = key.replace('_', ' ');
        if (value == null) {
            if (required) {
                errors.add("The " + label + " field is required.");
            }
            return null;
        }
        if (!(value instanceof String text)) {
            errors.add("The " + label + " field must be a string.");
            return null;
        }
        if (required && text.isBlank()) {
            errors.add("The " + label + " field is required.");
            return null;
        }
        int length = text.codePointCount(0, text.length());
        if (length < min) {
            errors.add("The " + label + " field must be at least " + min + " characters.");
            return null;
        }
        if (length > max) {
            errors.add("The " + label + " field must not be greater than " + max + " characters.");
            return null;
        }
        if (allowed != null && !allowed.contains(text)) {
            errors.add("The selected " + label + " is invalid.");
            return null;
        }
        return text;
    }

    /** A boolean argument: true, false, 1 or 0 (Laravel's boolean rule); null when absent. */
    protected static Boolean bool(Map<String, Object> arguments, String key, List<String> errors) {
        Object value = arguments.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number && (number.doubleValue() == 0 || number.doubleValue() == 1)) {
            return number.intValue() == 1;
        }
        if (value instanceof String text && ("0".equals(text) || "1".equals(text))) {
            return "1".equals(text);
        }
        errors.add("The " + key.replace('_', ' ') + " field must be true or false.");
        return null;
    }

    /** A whole number between {@code min} and {@code max}; null when absent. */
    protected static Integer integer(Map<String, Object> arguments, String key, int min, int max, List<String> errors) {
        Object value = arguments.get(key);
        String label = key.replace('_', ' ');
        if (value == null) {
            return null;
        }
        Double number = null;
        if (value instanceof Number given) {
            number = given.doubleValue();
        } else if (value instanceof String text) {
            try {
                number = Double.parseDouble(text.trim());
            } catch (NumberFormatException notANumber) {
                number = null;
            }
        }
        if (number == null || number != Math.rint(number) || number.isInfinite()) {
            errors.add("The " + label + " field must be an integer.");
            return null;
        }
        if (number < min) {
            errors.add("The " + label + " field must be at least " + min + ".");
            return null;
        }
        if (number > max) {
            errors.add("The " + label + " field must not be greater than " + max + ".");
            return null;
        }
        return number.intValue();
    }

    /** Puts {@code value} when it is not null. */
    protected static void put(Map<String, Object> validated, String key, Object value) {
        if (value != null) {
            validated.put(key, value);
        }
    }

    protected static List<String> list(String... values) {
        return new ArrayList<>(List.of(values));
    }
}
