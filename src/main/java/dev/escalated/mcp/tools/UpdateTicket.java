package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.McpSettings;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.mcp.TicketTool;
import dev.escalated.mcp.ToolException;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.security.RoutePermissions;
import dev.escalated.security.TicketAccess;
import dev.escalated.services.TicketService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(7)
public class UpdateTicket extends TicketTool {

    /** Live is a chat's own status; snoozing needs a time and merging a target, which this tool does not take. */
    private static final Set<TicketStatus> NOT_OFFERED = Set.of(TicketStatus.LIVE, TicketStatus.SNOOZED, TicketStatus.MERGED);

    static final List<String> STATUSES = Arrays.stream(TicketStatus.values())
            .filter(status -> !NOT_OFFERED.contains(status))
            .map(status -> status.name().toLowerCase(Locale.ROOT))
            .toList();

    static final List<String> PRIORITIES = Arrays.stream(TicketPriority.values())
            .map(priority -> priority.name().toLowerCase(Locale.ROOT))
            .toList();

    private final TicketService service;
    private final TicketPresenter presenter;
    private final McpSettings settings;
    private final TicketAccess access;

    public UpdateTicket(TicketRepository tickets, TicketService service, TicketPresenter presenter,
                        McpSettings settings, TicketAccess access) {
        super(tickets);
        this.service = service;
        this.presenter = presenter;
        this.settings = settings;
        this.access = access;
    }

    @Override
    public String name() {
        return "update_ticket";
    }

    @Override
    public String title() {
        return "Update a ticket";
    }

    @Override
    public String description() {
        return "Change a ticket's status or priority, or assign it to yourself. Give at least one of status, priority or "
                + "assign_to_me.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("reference", property("string", REFERENCE_DESCRIPTION));
        Map<String, Object> status = property("string", "The new status.");
        status.put("enum", STATUSES);
        properties.put("status", status);
        Map<String, Object> priority = property("string", "The new priority.");
        priority.put("enum", PRIORITIES);
        properties.put("priority", priority);
        properties.put("assign_to_me", property("boolean", "true assigns the ticket to you."));
        return properties;
    }

    @Override
    protected List<String> required() {
        return List.of("reference");
    }

    @Override
    public Map<String, Object> validate(Map<String, Object> arguments, List<String> errors) {
        Map<String, Object> valid = new LinkedHashMap<>();
        put(valid, "reference", string(arguments, "reference", true, 0, 255, null, errors));
        put(valid, "status", string(arguments, "status", false, 0, 255, STATUSES, errors));
        put(valid, "priority", string(arguments, "priority", false, 0, 255, PRIORITIES, errors));
        put(valid, "assign_to_me", bool(arguments, "assign_to_me", errors));
        return valid;
    }

    @Override
    public Map<String, Object> annotations() {
        Map<String, Object> hints = new LinkedHashMap<>();
        hints.put("readOnlyHint", false);
        hints.put("destructiveHint", false);
        hints.put("idempotentHint", true);
        hints.put("openWorldHint", false);
        return hints;
    }

    @Override
    public boolean enabled() {
        return settings.allowTicketUpdates();
    }

    @Override
    public String disabledMessage() {
        return "Changing tickets from an AI assistant is turned off by your Escalated admin. Use add_internal_note to "
                + "suggest the change, and a person can make it from the ticket page.";
    }

    @Override
    public List<String> permissionsFor(Map<String, Object> arguments) {
        List<String> required = new ArrayList<>();
        Object status = arguments.get("status");
        if (status != null || arguments.get("priority") != null) {
            required.add("ticket.edit");
        }
        if (status != null && RoutePermissions.CLOSING_STATUSES.contains(String.valueOf(status))) {
            required.add("ticket.close");
        }
        if (Boolean.TRUE.equals(arguments.get("assign_to_me"))) {
            required.add("ticket.assign");
        }
        return required;
    }

    /** Listed to an agent who may change tickets or take them. */
    @Override
    public boolean visibleWith(Collection<String> granted) {
        return granted.contains("ticket.edit") || granted.contains("ticket.assign");
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        String status = (String) arguments.get("status");
        String priorityName = (String) arguments.get("priority");
        TicketPriority priority = priorityName == null ? null : TicketPriority.valueOf(priorityName.toUpperCase(Locale.ROOT));
        boolean assign = Boolean.TRUE.equals(arguments.get("assign_to_me"));
        if (status == null && priority == null && !assign) {
            throw new ToolException("Nothing to change: give status, priority or assign_to_me.");
        }
        Ticket ticket = findTicket((String) arguments.get("reference"));
        String reference = ticket.getTicketNumber();
        Long agentId = caller.agent().getId();
        if (assign && access.enabled() && !access.canAssign(ticket, caller.agent())) {
            throw new ToolException("You may not assign ticket " + reference + ".");
        }

        List<String> changes = new ArrayList<>();
        String email = caller.agent().getEmail();
        if (status != null && !status.equals(TicketPresenter.status(ticket))) {
            service.changeStatusByName(ticket.getId(), status, email);
            changes.add("status set to " + status);
        }
        if (priority != null && ticket.getPriority() != priority) {
            service.update(ticket.getId(), null, null, priority);
            changes.add("priority set to " + priority.name().toLowerCase(Locale.ROOT));
        }
        if (assign && (ticket.getAssignedAgent() == null || !Objects.equals(ticket.getAssignedAgent().getId(), agentId))) {
            service.assign(ticket.getId(), agentId, email);
            changes.add("assigned to you");
        }
        Ticket fresh = tickets.findById(ticket.getId()).orElse(ticket);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticket", presenter.summary(fresh));
        result.put("changes", changes);
        result.put("message", changes.isEmpty()
                ? reference + " already had those values; nothing changed."
                : reference + ": " + String.join(", ", changes) + ".");
        return result;
    }
}
