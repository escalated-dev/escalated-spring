package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import dev.escalated.events.ReplyEvent;
import dev.escalated.events.TicketEvent;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketStatus;
import dev.escalated.services.ImportContext;
import dev.escalated.services.email.TicketMail.Kind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TicketMailListenerTest {

    private TicketMailNotifier notifier;
    private TicketMailListener listener;
    private Ticket ticket;

    @BeforeEach
    void setUp() {
        notifier = mock(TicketMailNotifier.class);
        listener = new TicketMailListener(notifier);
        ticket = new Ticket();
        ticket.setId(42L);
    }

    @Test
    void liveChatCannotBecomeQueuedMailWhenTheWorkerRunsAfterChatEnd() {
        ticket.setChannel("chat");
        ticket.setStatus(TicketStatus.LIVE);
        listener.onTicket(new TicketEvent(this, ticket, TicketEvent.Type.CREATED, "visitor@example.com"));
        Reply reply = new Reply();
        reply.setId(9L);
        reply.setTicket(ticket);
        listener.onReply(new ReplyEvent(this, reply, ReplyEvent.Type.CREATED, "agent@example.com"));
        verify(notifier, never()).dispatch(any());

        ticket.setStatus(TicketStatus.RESOLVED);
        reply.setId(10L);
        listener.onReply(new ReplyEvent(this, reply, ReplyEvent.Type.CREATED, "agent@example.com"));
        verify(notifier).dispatch(TicketMailNotifier.Job.reply(42L, 10L));
    }

    @Test
    void aNewTicketRemembersWhomItStartedAssignedTo() {
        AgentProfile agent = new AgentProfile();
        agent.setId(7L);
        ticket.setAssignedAgent(agent);

        TicketMailNotifier.Job job = TicketMailListener.job(
                new TicketEvent(this, ticket, TicketEvent.Type.CREATED, "customer@example.com"));

        assertThat(job.kind()).isEqualTo(Kind.NEW_TICKET);
        assertThat(job.agentId()).isEqualTo(7L);
        assertThat(job.actorEmail()).isEqualTo("customer@example.com");
    }

    @Test
    void anAssignmentNamesTheNewAssignee() {
        AgentProfile agent = new AgentProfile();
        agent.setId(7L);
        ticket.setAssignedAgent(agent);

        TicketMailNotifier.Job job = TicketMailListener.job(
                new TicketEvent(this, ticket, TicketEvent.Type.ASSIGNED, "admin@example.com"));

        assertThat(job.kind()).isEqualTo(Kind.TICKET_ASSIGNED);
        assertThat(job.agentId()).isEqualTo(7L);
    }

    @Test
    void statusChangesCarryTheOldAndNewStatus() {
        TicketMailNotifier.Job resolved = TicketMailListener.job(new TicketEvent(
                this, ticket, TicketEvent.Type.RESOLVED, "agent@example.com", "OPEN", "RESOLVED"));
        TicketMailNotifier.Job custom = TicketMailListener.job(new TicketEvent(
                this, ticket, TicketEvent.Type.STATUS_CHANGED, null, "OPEN", "OPEN")
                .withCustomStatuses("triage", "waiting-on-parts", "open", "open"));

        assertThat(resolved.kind()).isEqualTo(Kind.STATUS_CHANGED);
        assertThat(resolved.oldStatus()).isEqualTo("OPEN");
        assertThat(resolved.newStatus()).isEqualTo("RESOLVED");
        assertThat(custom.oldStatus()).isEqualTo("triage");
        assertThat(custom.newStatus()).isEqualTo("waiting-on-parts");
    }

    @Test
    void otherTicketEventsSendNothing() {
        assertThat(TicketMailListener.job(new TicketEvent(this, ticket, TicketEvent.Type.TAG_ADDED, null))).isNull();
        assertThat(TicketMailListener.job(new TicketEvent(this, ticket, TicketEvent.Type.UNASSIGNED, null))).isNull();
        assertThat(TicketMailListener.job(
                new TicketEvent(this, ticket, TicketEvent.Type.STATUS_CHANGED, null, "OPEN", "OPEN"))).isNull();
    }

    @Test
    void publicRepliesAreDispatchedAndInternalNotesAreNot() {
        Reply reply = new Reply();
        reply.setId(9L);
        reply.setTicket(ticket);
        listener.onReply(new ReplyEvent(this, reply, ReplyEvent.Type.CREATED, "a@example.com"));
        verify(notifier).dispatch(TicketMailNotifier.Job.reply(42L, 9L));

        Reply note = new Reply();
        note.setId(10L);
        note.setTicket(ticket);
        note.setInternal(true);
        listener.onReply(new ReplyEvent(this, note, ReplyEvent.Type.CREATED, "a@example.com"));
        verify(notifier, never()).dispatch(TicketMailNotifier.Job.reply(42L, 10L));
    }

    @Test
    void importedHistoryIsNeverEmailed() {
        Reply reply = new Reply();
        reply.setId(9L);
        reply.setTicket(ticket);

        ImportContext.suppress(() -> {
            listener.onTicket(new TicketEvent(this, ticket, TicketEvent.Type.CREATED, "c@example.com"));
            listener.onReply(new ReplyEvent(this, reply, ReplyEvent.Type.CREATED, "c@example.com"));
            return null;
        });

        verify(notifier, never()).dispatch(any());
    }
}
