package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.McpTool;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.models.CannedResponse;
import dev.escalated.repositories.CannedResponseRepository;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(4)
public class ListCannedResponses extends McpTool {

    public static final int LIMIT = 50;

    private final CannedResponseRepository responses;

    public ListCannedResponses(CannedResponseRepository responses) {
        this.responses = responses;
    }

    @Override
    public String name() {
        return "list_canned_responses";
    }

    @Override
    public String title() {
        return "List canned responses";
    }

    @Override
    public String description() {
        return "List the saved replies (canned responses) you can use, optionally matching a search term in the title "
                + "or text. At most " + LIMIT + " are returned.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("search", property("string", "Words to match in the title or text."));
        return properties;
    }

    @Override
    public Map<String, Object> validate(Map<String, Object> arguments, List<String> errors) {
        Map<String, Object> valid = new LinkedHashMap<>();
        put(valid, "search", string(arguments, "search", false, 0, 200, null, errors));
        return valid;
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        String search = arguments.get("search") instanceof String given ? given.trim().toLowerCase(Locale.ROOT) : "";
        List<Map<String, Object>> results = responses.findAccessibleByAgent(caller.agent().getId()).stream()
                .filter(response -> search.isEmpty()
                        || lower(response.getTitle()).contains(search)
                        || lower(response.getContent()).contains(search))
                .sorted(Comparator.comparing((CannedResponse response) -> lower(response.getTitle()))
                        .thenComparing(CannedResponse::getId))
                .limit(LIMIT)
                .map(response -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", response.getId());
                    row.put("title", response.getTitle());
                    row.put("body", TicketPresenter.text(response.getContent()));
                    return row;
                })
                .toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("canned_responses", results);
        result.put("count", results.size());
        return result;
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
