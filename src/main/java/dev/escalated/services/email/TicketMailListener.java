package dev.escalated.services.email;

import dev.escalated.events.ReplyEvent;
import dev.escalated.events.TicketEvent;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketStatus;
import dev.escalated.services.ImportContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Hands ticket and reply events to {@link TicketMailNotifier} once the change that raised them
 * has committed ({@code fallbackExecution} keeps events raised outside a transaction).
 *
 * <p>This runs on the thread that made the change, so import mode ({@link ImportContext}) is
 * seen and imported history is never emailed; the notifier then works on its own thread. What
 * the email needs to know about the moment of the change (who did it, whom the ticket started
 * assigned to, the old and new status) is taken from the event here.
 */
@Component
public class TicketMailListener {

    private static final Logger log = LoggerFactory.getLogger(TicketMailListener.class);

    private final TicketMailNotifier notifier;

    public TicketMailListener(TicketMailNotifier notifier) {
        this.notifier = notifier;
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onTicket(TicketEvent event) {
        if (ImportContext.isImporting()) {
            return;
        }
        try {
            TicketMailNotifier.Job job = job(event);
            if (job != null) {
                notifier.dispatch(job);
            }
        } catch (RuntimeException failed) {
            log.warn("Escalated could not queue ticket email for {}: {}", event.getType(), failed.getMessage());
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onReply(ReplyEvent event) {
        if (ImportContext.isImporting() || event.getType() != ReplyEvent.Type.CREATED) {
            return;
        }
        try {
            Reply reply = event.getReply();
            // Internal notes are never emailed (escalated-laravel raises no ReplyCreated for them).
            if (reply == null || reply.getId() == null || reply.isInternal() || reply.getTicket() == null) {
                return;
            }
            // A queued job could otherwise run after the chat has ended.
            if (reply.getTicket().getStatus() != TicketStatus.LIVE) {
                notifier.dispatch(TicketMailNotifier.Job.reply(reply.getTicket().getId(), reply.getId()));
            }
        } catch (RuntimeException failed) {
            log.warn("Escalated could not queue reply email: {}", failed.getMessage());
        }
    }

    /** The job for a ticket event, or null when the event sends no email. */
    static TicketMailNotifier.Job job(TicketEvent event) {
        Ticket ticket = event.getTicket();
        if (ticket == null || ticket.getId() == null || ticket.getStatus() == TicketStatus.LIVE) {
            return null;
        }
        return switch (event.getType()) {
            case CREATED -> TicketMailNotifier.Job.newTicket(ticket.getId(),
                    ticket.getAssignedAgent() == null ? null : ticket.getAssignedAgent().getId(), event.getActorEmail());
            case ASSIGNED -> ticket.getAssignedAgent() == null ? null
                    : TicketMailNotifier.Job.assigned(ticket.getId(), ticket.getAssignedAgent().getId(),
                            event.getActorEmail());
            case STATUS_CHANGED, RESOLVED, CLOSED, REOPENED -> statusJob(event, ticket);
            default -> null;
        };
    }

    /**
     * A status change, named by its custom statuses when one is involved (a move between two
     * custom statuses of one built-in status is still a change people see).
     */
    private static TicketMailNotifier.Job statusJob(TicketEvent event, Ticket ticket) {
        String oldStatus = event.getOldValue();
        String newStatus = event.getNewValue();
        if (event.hasStatusDetail()) {
            if (event.getOldCustomStatus() != null) {
                oldStatus = event.getOldCustomStatus();
            }
            if (event.getNewCustomStatus() != null) {
                newStatus = event.getNewCustomStatus();
            }
        }
        if (oldStatus == null || newStatus == null || oldStatus.equalsIgnoreCase(newStatus)) {
            return null;
        }
        return TicketMailNotifier.Job.statusChanged(ticket.getId(), oldStatus, newStatus, event.getActorEmail());
    }
}
