package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.mcp.TicketTool;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.TicketService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** add_internal_note and reply_to_customer: a reply or note written as the token's agent. */
abstract class ReplyTool extends TicketTool {

    /** Stored on every reply and note made through MCP. */
    static final Map<String, Object> SOURCE = Map.of("source", "mcp");

    private final TicketService service;
    private final TicketPresenter presenter;

    ReplyTool(TicketRepository tickets, TicketService service, TicketPresenter presenter) {
        super(tickets);
        this.service = service;
        this.presenter = presenter;
    }

    protected abstract boolean internal();

    @Override
    protected List<String> required() {
        return List.of("reference", "body");
    }

    @Override
    public Map<String, Object> validate(Map<String, Object> arguments, List<String> errors) {
        Map<String, Object> valid = new LinkedHashMap<>();
        put(valid, "reference", string(arguments, "reference", true, 0, 255, null, errors));
        put(valid, "body", string(arguments, "body", true, 0, 65535, null, errors));
        return valid;
    }

    @Override
    public Map<String, Object> annotations() {
        Map<String, Object> hints = new LinkedHashMap<>();
        hints.put("readOnlyHint", false);
        hints.put("destructiveHint", false);
        hints.put("idempotentHint", false);
        hints.put("openWorldHint", !internal());
        return hints;
    }

    protected Map<String, Object> write(Map<String, Object> arguments, McpCaller caller, String key, String message) {
        Ticket ticket = findTicket((String) arguments.get("reference"));
        Reply reply = service.addReply(ticket.getId(), (String) arguments.get("body"), caller.displayName(),
                caller.agent().getEmail(), "agent", internal(), SOURCE);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reference", ticket.getTicketNumber());
        result.put(key, presenter.message(ticket, reply));
        result.put("message", message.replace(":reference", ticket.getTicketNumber()));
        return result;
    }
}
