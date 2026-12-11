package dev.escalated.mcp.tools;

import dev.escalated.mcp.McpCaller;
import dev.escalated.mcp.McpSettings;
import dev.escalated.mcp.TicketPresenter;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.TicketService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(6)
public class ReplyToCustomer extends ReplyTool {

    private final McpSettings settings;

    public ReplyToCustomer(TicketRepository tickets, TicketService service, TicketPresenter presenter,
                           McpSettings settings) {
        super(tickets, service, presenter);
        this.settings = settings;
    }

    @Override
    protected boolean internal() {
        return false;
    }

    @Override
    public String name() {
        return "reply_to_customer";
    }

    @Override
    public String title() {
        return "Reply to the customer";
    }

    @Override
    public String description() {
        return "Send a public reply on a ticket, as you. The customer receives it (usually by email), so only send text "
                + "you have confirmed with the person you are helping.";
    }

    @Override
    protected Map<String, Object> properties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("reference", property("string", REFERENCE_DESCRIPTION));
        properties.put("body", property("string", "The reply text the customer will receive (plain text)."));
        return properties;
    }

    @Override
    public boolean enabled() {
        return settings.allowCustomerReplies();
    }

    @Override
    public String disabledMessage() {
        return "Replying to customers from an AI assistant is turned off by your Escalated admin. Use add_internal_note "
                + "to leave the reply as an internal note, and a person can send it from the ticket page.";
    }

    @Override
    public List<String> permissionsFor(Map<String, Object> arguments) {
        return List.of("reply.create");
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> arguments, McpCaller caller) {
        return write(arguments, caller, "reply", "Reply sent on :reference.");
    }
}
