package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketFollower;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.services.EmailService;
import jakarta.mail.internet.MimeMessage;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Reply-To on each ticket email. With agent replies off (the default) every email keeps the
 * ticket's signed address, as before. With them on, a staff recipient's email carries an address
 * signed for that ticket and that person, and everyone else keeps the ticket's address.
 */
class AgentReplyAddressNotificationTest extends AgentReplyMailTestSupport {

    private AgentProfile admin;
    private AgentProfile follower;

    @BeforeEach
    void setUpSwitches() {
        settle();
        outbox.clear();
        switches.save(TicketMailSettings.NOTIFY_AGENTS, true);
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);
        admin = agent("admin", true);
        follower = agent("follower", false);
    }

    private Ticket newTicket(String requester) {
        Ticket created = ticketService.create("Hello " + unique, "Body", "Sam", requester, TicketPriority.LOW, null);
        createdTickets.add(created.getId());
        return created;
    }

    private List<MimeMessage> awaitMail(Ticket on, int count) {
        await().atMost(PATIENCE).until(() -> mailFor(on).size() >= count);
        settle();
        List<MimeMessage> all = mailFor(on);
        assertThat(all).hasSize(count);
        return all;
    }

    /** New ticket, assignment, a customer reply, an agent reply and a status change. */
    private List<MimeMessage> everyKindOfNotification(Ticket on) {
        followers.save(new TicketFollower(on.getId(), String.valueOf(follower.getId())));
        awaitMail(on, 1);
        ticketService.assign(on.getId(), agent.getId(), admin.getEmail());
        awaitMail(on, 2);
        ticketService.addReply(on.getId(), "Still burning", "Sam", customer, "customer", false);
        awaitMail(on, 4);
        ticketService.addReply(on.getId(), "Unplug it", agent.getName(), agent.getEmail(), "agent", false);
        awaitMail(on, 6);
        ticketService.changeStatus(on.getId(), TicketStatus.RESOLVED, agent.getEmail());
        return awaitMail(on, 8);
    }

    private static String ticketAddressPattern(Ticket on) {
        return "reply\\+" + on.getId() + "\\.[a-f0-9]{8}@support\\.example\\.com";
    }

    @Test
    void underTheDefaultsEveryEmailKeepsTheTicketsReplyToWithNoMarkerOrHint() throws Exception {
        properties.getEmail().getAgentReplies().setEnabled(false);
        Ticket on = newTicket(customer);

        for (MimeMessage message : everyKindOfNotification(on)) {
            assertThat(replyTo(message)).matches(ticketAddressPattern(on));
            assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(on.getId());
            assertThat(text(message)).doesNotContain(QuotedReply.markerLine()).doesNotContain(EmailService.AGENT_REPLY_HINT);
        }
    }

    @Test
    void withAgentRepliesOnStaffGetTheirOwnAddressAndTheRequesterKeepsTheTickets() throws Exception {
        Ticket on = newTicket(customer);

        List<MimeMessage> mail = everyKindOfNotification(on);

        int staff = 0;
        for (MimeMessage message : mail) {
            String to = recipient(message);
            String replyTo = replyTo(message);
            String body = text(message);
            assertThat(body).startsWith(QuotedReply.markerLine());
            if (to.equals(customer)) {
                assertThat(replyTo).matches(ticketAddressPattern(on));
                assertThat(body).doesNotContain(EmailService.AGENT_REPLY_HINT);
            } else {
                staff++;
                AgentProfile who = to.equals(agent.getEmail()) ? agent : follower;
                assertThat(to).isEqualTo(who.getEmail());
                assertThat(MessageIdUtil.verifyAgentReplyTo(replyTo, SECRET))
                        .contains(new MessageIdUtil.AgentReplyTarget(on.getId(), String.valueOf(who.getId())));
                assertThat(body).contains(EmailService.AGENT_REPLY_HINT);
            }
        }
        // The assignment, both copies of the customer's reply, and the follower's copies of the
        // agent's reply and of the status change.
        assertThat(staff).isEqualTo(5);
    }

    @Test
    void aStaffMemberWhoIsTheRequesterKeepsTheTicketsAddress() throws Exception {
        Ticket on = newTicket(follower.getEmail());

        MimeMessage created = awaitMail(on, 1).get(0);

        assertThat(recipient(created)).isEqualTo(follower.getEmail());
        assertThat(replyTo(created)).matches(ticketAddressPattern(on));
        assertThat(text(created)).doesNotContain(EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void theAdminSettingCanTurnTheAgentAddressOff() throws Exception {
        settings.set(InboundEmailSettings.AGENT_REPLIES_ENABLED, "0", InboundEmailSettings.GROUP);
        Ticket on = newTicket(customer);
        awaitMail(on, 1);

        ticketService.assign(on.getId(), agent.getId(), admin.getEmail());

        MimeMessage assigned = awaitMail(on, 2).get(1);
        assertThat(recipient(assigned)).isEqualTo(agent.getEmail());
        assertThat(replyTo(assigned)).matches(ticketAddressPattern(on));
        assertThat(text(assigned)).doesNotContain(QuotedReply.markerLine());
    }
}
