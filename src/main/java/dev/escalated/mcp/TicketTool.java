package dev.escalated.mcp;

import dev.escalated.models.Ticket;
import dev.escalated.repositories.TicketRepository;
import java.util.Locale;
import java.util.Optional;

/**
 * A tool that works on one ticket. Lookups run inside the ticket visibility scope the endpoint opens
 * for the token's agent, so a ticket that does not exist and one the agent may not see get the same
 * answer.
 */
public abstract class TicketTool extends McpTool {

    protected final TicketRepository tickets;

    protected TicketTool(TicketRepository tickets) {
        this.tickets = tickets;
    }

    /** The ticket with this reference (ESC-1042), the same in upper case, or this id. */
    protected Ticket findTicket(String given) {
        String reference = given == null ? "" : stripHash(given.trim());
        Optional<Ticket> ticket = Optional.empty();
        if (!reference.isEmpty()) {
            ticket = tickets.findByTicketNumber(reference);
            String upper = reference.toUpperCase(Locale.ROOT);
            if (ticket.isEmpty() && !upper.equals(reference)) {
                ticket = tickets.findByTicketNumber(upper);
            }
            if (ticket.isEmpty() && reference.chars().allMatch(Character::isDigit) && reference.length() < 19) {
                ticket = tickets.findById(Long.parseLong(reference));
            }
        }
        return ticket.orElseThrow(() ->
                new ToolException("Ticket " + reference + " was not found, or you do not have access to it."));
    }

    private static String stripHash(String reference) {
        int start = 0;
        while (start < reference.length() && reference.charAt(start) == '#') {
            start++;
        }
        return reference.substring(start);
    }
}
