package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.McpTool;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.mcp.ToolException;
import dev.escalated.models.Department;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.ui.UiTicketFilters;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.data.domain.Page;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

@Component
@Order(1)
public class ListTickets extends McpTool {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    /** Every status but snoozed, which the list leaves out. */
    static final List<String> STATUSES = Arrays.stream(TicketStatus.values())
            .filter(status -> status != TicketStatus.SNOOZED)
            .map(status -> status.name().toLowerCase(Locale.ROOT))
            .toList();

    private final TicketRepository tickets;
    private final DepartmentRepository departments;
    private final TicketPresenter presenter;

    public ListTickets(TicketRepository tickets, DepartmentRepository departments, TicketPresenter presenter) {
        this.tickets = tickets;
        this.departments = departments;
        this.presenter = presenter;
    }

    @Override
    public String name() {
        return "list_tickets";
    }

    @Override
    public String title() {
        return "List tickets";
    }

    @Override
    public String description() {
        return "List support tickets you can see, most recently active first. Filter by status, by tickets assigned to "
                + "you, unassigned tickets, department or a search term. Snoozed tickets are left out. Returns summaries; "
                + "call get_ticket for the conversation.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> status = property("string", "Only tickets with this status.");
        status.put("enum", STATUSES);
        properties.put("status", status);
        properties.put("assigned_to_me", property("boolean", "Only tickets assigned to you."));
        properties.put("unassigned", property("boolean", "Only tickets with no assignee."));
        properties.put("department", property("string", "Department name or id."));
        properties.put("search", property("string", "Words to match in the subject, reference or requester."));
        Map<String, Object> limit = property("integer",
                "How many tickets to return (default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT + ").");
        limit.put("minimum", 1);
        limit.put("maximum", MAX_LIMIT);
        properties.put("limit", limit);
        return properties;
    }

    @Override
    public Map<String, Object> validate(Map<String, Object> arguments, List<String> errors) {
        Map<String, Object> valid = new LinkedHashMap<>();
        put(valid, "status", string(arguments, "status", false, 0, 255, STATUSES, errors));
        put(valid, "assigned_to_me", bool(arguments, "assigned_to_me", errors));
        put(valid, "unassigned", bool(arguments, "unassigned", errors));
        put(valid, "department", string(arguments, "department", false, 0, 255, null, errors));
        put(valid, "search", string(arguments, "search", false, 0, 255, null, errors));
        put(valid, "limit", integer(arguments, "limit", 1, MAX_LIMIT, errors));
        return valid;
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        int limit = (Integer) arguments.getOrDefault("limit", DEFAULT_LIMIT);
        Map<String, String> filters = new HashMap<>();
        filters.put("sort_by", "updated_at");
        filters.put("sort_dir", "desc");
        filters.put("per_page", String.valueOf(limit));
        if (arguments.get("status") instanceof String status && !status.isEmpty()) {
            filters.put("status", status);
        }
        if (Boolean.TRUE.equals(arguments.get("assigned_to_me"))) {
            filters.put("assigned_to", String.valueOf(caller.agent().getId()));
        }
        if (Boolean.TRUE.equals(arguments.get("unassigned"))) {
            filters.put("unassigned", "1");
        }
        if (arguments.get("department") instanceof String department && !department.isBlank()) {
            filters.put("department_id", String.valueOf(departmentId(department.trim())));
        }
        if (arguments.get("search") instanceof String search && !search.isBlank()) {
            filters.put("search", search.trim());
        }
        Specification<Ticket> notSnoozed = (root, query, cb) -> cb.notEqual(root.get("status"), TicketStatus.SNOOZED);
        Page<Ticket> page = tickets.findAll(
                UiTicketFilters.specification(filters, caller.agent().getId()).and(notSnoozed),
                UiTicketFilters.pageable(filters));
        List<Map<String, Object>> rows = page.getContent().stream().map(presenter::summary).toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tickets", rows);
        result.put("count", rows.size());
        result.put("total", page.getTotalElements());
        result.put("has_more", page.hasNext());
        return result;
    }

    private long departmentId(String department) {
        List<Department> all = departments.findAll();
        for (Department candidate : all) {
            if (department.equals(candidate.getName()) || department.equals(String.valueOf(candidate.getId()))) {
                return candidate.getId();
            }
        }
        String lower = department.toLowerCase(Locale.ROOT);
        for (Department candidate : all) {
            if (candidate.getName() != null && candidate.getName().toLowerCase(Locale.ROOT).equals(lower)) {
                return candidate.getId();
            }
        }
        throw new ToolException("No department named \"" + department + "\".");
    }
}
