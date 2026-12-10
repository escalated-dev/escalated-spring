package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.services.email.inbound.InboundEmailService.Outcome;
import dev.escalated.services.email.inbound.InboundEmailService.ProcessResult;
import dev.escalated.services.email.inbound.InboundMessage;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * What an emailed reply does to a resolved or closed ticket ({@code reopen_on_requester_reply},
 * {@code reopen_on_agent_reply}), and cutting quoted history from a requester's reply
 * ({@code strip_quoted_requester_replies}). The cases are escalated-laravel's
 * ReopenOnEmailReplyTest and RequesterQuotedReplyTest.
 */
class ReopenOnEmailReplyTest extends AgentReplyMailTestSupport {

    private Ticket ticketIn(TicketStatus status) {
        Ticket created = ticketService.create("Hello " + unique, "Body", "Sam", customer, TicketPriority.LOW, null);
        createdTickets.add(created.getId());
        Ticket stored = tickets.findById(created.getId()).orElseThrow();
        stored.setStatus(status);
        return tickets.save(stored);
    }

    private TicketStatus statusOf(Ticket on) {
        return tickets.findById(on.getId()).orElseThrow().getStatus();
    }

    private void emailedReply(String kind, Ticket on) {
        boolean agentReply = "agent".equals(kind);
        String to = agentReply ? agentAddress(on, agent) : MessageIdUtil.buildReplyTo(on.getId(), SECRET, DOMAIN);
        ProcessResult result = process(email(agentReply ? agent.getEmail() : customer, to, "One more thing.", null, Map.of(),
                dmarcPass(agentReply ? "example.com" : "customer.test")));

        assertThat(result.outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(on)).hasSize(1);
    }

    private void configure(String kind, String mode) {
        if ("agent".equals(kind)) {
            properties.getEmail().getReopenOnReply().setAgent(mode);
        } else {
            properties.getEmail().getReopenOnReply().setRequester(mode);
        }
    }

    static Stream<Arguments> everyKindAndValue() {
        return Stream.of(
                Arguments.of("requester", "always", TicketStatus.RESOLVED, TicketStatus.REOPENED),
                Arguments.of("requester", "always", TicketStatus.CLOSED, TicketStatus.REOPENED),
                Arguments.of("requester", "resolved_only", TicketStatus.RESOLVED, TicketStatus.REOPENED),
                Arguments.of("requester", "resolved_only", TicketStatus.CLOSED, TicketStatus.CLOSED),
                Arguments.of("requester", "never", TicketStatus.RESOLVED, TicketStatus.RESOLVED),
                Arguments.of("requester", "never", TicketStatus.CLOSED, TicketStatus.CLOSED),
                Arguments.of("agent", "always", TicketStatus.RESOLVED, TicketStatus.REOPENED),
                Arguments.of("agent", "always", TicketStatus.CLOSED, TicketStatus.REOPENED),
                Arguments.of("agent", "resolved_only", TicketStatus.RESOLVED, TicketStatus.REOPENED),
                Arguments.of("agent", "resolved_only", TicketStatus.CLOSED, TicketStatus.CLOSED),
                Arguments.of("agent", "never", TicketStatus.RESOLVED, TicketStatus.RESOLVED),
                Arguments.of("agent", "never", TicketStatus.CLOSED, TicketStatus.CLOSED));
    }

    @ParameterizedTest(name = "{0}, {1}, {2}")
    @MethodSource("everyKindAndValue")
    void followsReopenOnReplyForEachKindOfReplyAndEachValue(String kind, String mode, TicketStatus from,
                                                            TicketStatus expected) {
        configure(kind, mode);
        Ticket on = ticketIn(from);

        emailedReply(kind, on);

        assertThat(statusOf(on)).isEqualTo(expected);
    }

    @Test
    void reopensOnRequesterRepliesAndLeavesAgentRepliesAloneByDefault() {
        Ticket requesterTicket = ticketIn(TicketStatus.CLOSED);
        Ticket agentTicket = ticketIn(TicketStatus.RESOLVED);

        emailedReply("requester", requesterTicket);
        emailedReply("agent", agentTicket);

        assertThat(statusOf(requesterTicket)).isEqualTo(TicketStatus.REOPENED);
        assertThat(statusOf(agentTicket)).isEqualTo(TicketStatus.RESOLVED);
    }

    @Test
    void fallsBackToTheDefaultsWhenConfigurationHoldsAnUnknownValueOrNone() {
        properties.getEmail().getReopenOnReply().setRequester("sometimes");
        properties.getEmail().getReopenOnReply().setAgent(null);
        Ticket requesterTicket = ticketIn(TicketStatus.RESOLVED);
        Ticket agentTicket = ticketIn(TicketStatus.RESOLVED);

        emailedReply("requester", requesterTicket);
        emailedReply("agent", agentTicket);

        assertThat(statusOf(requesterTicket)).isEqualTo(TicketStatus.REOPENED);
        assertThat(statusOf(agentTicket)).isEqualTo(TicketStatus.RESOLVED);
    }

    static Stream<Arguments> settingOverConfiguration() {
        return Stream.of(
                Arguments.of("requester", "always", "never", TicketStatus.RESOLVED),
                Arguments.of("agent", "never", "always", TicketStatus.REOPENED));
    }

    @ParameterizedTest(name = "{0}: configured {1}, saved {2}")
    @MethodSource("settingOverConfiguration")
    void letsTheAdminSettingOverrideConfiguration(String kind, String configured, String saved, TicketStatus expected) {
        configure(kind, configured);
        settings.set("reopen_on_" + kind + "_reply", saved, InboundEmailSettings.GROUP);
        Ticket on = ticketIn(TicketStatus.RESOLVED);

        emailedReply(kind, on);

        assertThat(statusOf(on)).isEqualTo(expected);
    }

    @Test
    void doesNotReopenForAnInternalNoteSentByEmail() {
        properties.getEmail().getReopenOnReply().setAgent("always");
        Ticket on = ticketIn(TicketStatus.RESOLVED);

        process(email(agent.getEmail(), agentAddress(on, agent), "#note\nChecked the logs.", null, Map.of(),
                dmarcPass("example.com")));

        assertThat(statusOf(on)).isEqualTo(TicketStatus.RESOLVED);
        assertThat(replies(on)).extracting(Reply::isInternal).containsExactly(true);
    }

    // ---- Quoted history on a requester's reply ----------------------------------------------------

    private Reply requesterReply(String body) {
        ProcessResult result = process(email(customer, MessageIdUtil.buildReplyTo(ticket.getId(), SECRET, DOMAIN), body, null,
                Map.of(), null));
        assertThat(result.outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        List<Reply> replies = replies(ticket);
        return replies.get(replies.size() - 1);
    }

    @Test
    void keepsARequesterReplyWholeByDefaultAsBefore() {
        String body = QuotedReplyTest.fixture("apple-ios.txt");

        assertThat(requesterReply(body).getBody()).isEqualTo(body);
    }

    @Test
    void cutsQuotedHistoryFromARequesterReplyWhenTurnedOnInConfiguration() {
        properties.getEmail().setStripQuotedRequesterReplies(true);

        assertThat(requesterReply(QuotedReplyTest.fixture("apple-ios.txt")).getBody())
                .isEqualTo("Thanks, that fixed it.\n\nSent from my iPhone");
    }

    @Test
    void cutsQuotedHistoryFromARequesterReplyWhenTurnedOnInSettings() {
        settings.set(InboundEmailSettings.STRIP_QUOTED_REQUESTER_REPLIES, "1", InboundEmailSettings.GROUP);

        assertThat(requesterReply(QuotedReplyTest.fixture("apple-ios.txt")).getBody())
                .isEqualTo("Thanks, that fixed it.\n\nSent from my iPhone");
    }

    @Test
    void opensANewTicketFromAForwardedMessageWithItsQuotedHistoryIntact() {
        properties.getEmail().setStripQuotedRequesterReplies(true);
        String body = "Please look at this.\n\n-----Original Message-----\nFrom: Vendor\nSent: Monday\n\nThe order is late.";

        InboundMessage forwarded = email(customer, "support@" + DOMAIN, body, null, Map.of(), null);
        ProcessResult result = process(forwarded);
        createdTickets.add(result.ticketId());

        assertThat(result.outcome()).isEqualTo(Outcome.CREATED_NEW);
        assertThat(tickets.findById(result.ticketId()).orElseThrow().getBody()).isEqualTo(body);
    }
}
