package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.TicketService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(5)
public class AddInternalNote extends ReplyTool {

    public AddInternalNote(TicketRepository tickets, TicketService service, TicketPresenter presenter) {
        super(tickets, service, presenter);
    }

    @Override
    protected boolean internal() {
        return true;
    }

    @Override
    public String name() {
        return "add_internal_note";
    }

    @Override
    public String title() {
        return "Add an internal note";
    }

    @Override
    public String description() {
        return "Add an internal note to a ticket, as you. Internal notes are seen by agents only, never by the customer. "
                + "Use this for summaries, findings and draft replies for a person to review.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("reference", property("string", REFERENCE_DESCRIPTION));
        properties.put("body", property("string", "The note text (plain text)."));
        return properties;
    }

    @Override
    public List<String> permissionsFor(Map<String, Object> arguments) {
        return List.of("reply.create_internal");
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        return write(arguments, caller, "note", "Internal note added to :reference.");
    }
}
