package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Department;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.services.email.inbound.InboundAttachment;
import dev.escalated.services.email.inbound.InboundEmailService;
import dev.escalated.services.email.inbound.InboundEmailService.Outcome;
import dev.escalated.services.email.inbound.InboundEmailService.ProcessResult;
import dev.escalated.services.email.inbound.InboundMessage;
import dev.escalated.services.email.inbound.SESInboundParser;
import dev.escalated.services.email.inbound.SnsTestSigning;
import jakarta.mail.internet.MimeMessage;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Agent reply by email: a staff member answers a notification from their own mailbox and the
 * reply posts on the ticket as them. The cases are escalated-laravel's AgentEmailReplyTest.
 */
class AgentEmailReplyTest extends AgentReplyMailTestSupport {

    @Autowired private DepartmentRepository departments;
    @Autowired private SESInboundParser sesParser;

    private long ticketCount() {
        return tickets.count();
    }

    private void assertRejected(ProcessResult result, String reason) {
        assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.reason()).isEqualTo(reason);
        assertThat(replies(ticket)).isEmpty();
    }

    @Test
    void postsAnAgentReplyOnTheTicketAndMailsTheCustomerOnce() throws Exception {
        settle();
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);
        long before = ticketCount();

        ProcessResult result = process(agentEmail(agentAddress(ticket, agent)));

        assertThat(result.outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(result.ticketId()).isEqualTo(ticket.getId());
        List<Reply> replies = replies(ticket);
        assertThat(replies).hasSize(1);
        Reply reply = replies.get(0);
        assertThat(reply.getId()).isEqualTo(result.replyId());
        assertThat(reply.getAuthorEmail()).isEqualTo(agent.getEmail());
        assertThat(reply.getAuthorName()).isEqualTo(agent.getName());
        assertThat(reply.getAuthorType()).isEqualTo("agent");
        assertThat(reply.isInternal()).isFalse();
        assertThat(reply.getBody()).isEqualTo("The replacement ships Monday.");
        assertThat(ticketCount()).isEqualTo(before);

        await().atMost(PATIENCE).until(() -> !mailFor(ticket).isEmpty());
        settle();
        List<MimeMessage> mail = mailFor(ticket);
        assertThat(mail).hasSize(1);
        assertThat(recipient(mail.get(0))).isEqualTo(customer);
        assertThat(text(mail.get(0))).contains("The replacement ships Monday.");
        assertThat(noticesTo(agent.getEmail())).isEmpty();
    }

    @Test
    void findsTheAgentAddressInDeliveredToWhenTheProviderReportsAnotherRecipient() {
        InboundMessage message = email(agent.getEmail(), "support@" + DOMAIN, "Done.", null,
                Map.of("Delivered-To", agentAddress(ticket, agent)), dmarcPass("example.com"));

        assertThat(process(message).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    @Test
    void keepsTodaysBehaviourForAnAgentWritingToTheRequesterAddress() {
        long before = ticketCount();

        ProcessResult result = process(agentEmail(MessageIdUtil.buildReplyTo(ticket.getId(), SECRET, DOMAIN)));
        createdTickets.add(result.ticketId());

        assertThat(result.outcome()).isEqualTo(Outcome.CREATED_NEW);
        assertThat(result.ticketId()).isNotEqualTo(ticket.getId());
        assertThat(ticketCount()).isEqualTo(before + 1);
        assertThat(replies(ticket)).isEmpty();
    }

    @Test
    void rejectsAReplyFromAnotherFromAddressAndTellsTheAgentAtTheirStoredAddress() throws Exception {
        settle();
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);
        long before = ticketCount();
        InboundMessage spoofed = email("attacker@evil.test", agentAddress(ticket, agent), "Refund approved", null, Map.of(),
                dmarcPass("evil.test"));

        assertRejected(process(spoofed), InboundEmailService.REJECT_SENDER_MISMATCH);

        assertThat(ticketCount()).isEqualTo(before);
        List<MimeMessage> notices = noticesTo(agent.getEmail());
        assertThat(notices).hasSize(1);
        assertThat(noticesTo("attacker@evil.test")).isEmpty();
        MimeMessage notice = notices.get(0);
        assertThat(notice.getSubject()).isEqualTo("Your reply to " + ticket.getTicketNumber() + " did not post");
        assertThat(notice.getHeader("Auto-Submitted")[0]).isEqualTo("auto-generated");
        assertThat(notice.getHeader("Reply-To")).isNull();
        assertThat(text(notice)).contains("does not match your account",
                "https://support.example.com/escalated/agent/tickets/" + ticket.getTicketNumber());
        settle();
        assertThat(mailFor(ticket)).isEmpty();
    }

    @Test
    void rejectsAReplyThatFailsDmarcWhileAuthenticationIsRequired() throws Exception {
        SenderAuthentication.Result failed = SenderAuthentication.fromAuthenticationResults("mx." + DOMAIN
                + "; spf=fail smtp.mailfrom=example.com; dkim=none; dmarc=fail header.from=example.com");

        assertRejected(process(agentEmail(agentAddress(ticket, agent)).withAuthentication(failed)),
                InboundEmailService.REJECT_NOT_AUTHENTICATED);
        assertThat(noticesTo(agent.getEmail())).hasSize(1);
    }

    @Test
    void rejectsAReplyWithNoAuthenticationResultsWhileAuthenticationIsRequired() {
        assertRejected(process(agentEmail(agentAddress(ticket, agent)).withAuthentication(null)),
                InboundEmailService.REJECT_NOT_AUTHENTICATED);
    }

    @Test
    void rejectsHeaderResultsWhileNoTrustedAuthservIdIsConfiguredAndSaysSetupIsUnfinished() throws Exception {
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of());

        // A passing header, as the sender could have written it themselves.
        assertRejected(process(agentEmail(agentAddress(ticket, agent))),
                InboundEmailService.REJECT_AUTHENTICATION_NOT_CONFIGURED);
        assertThat(text(noticesTo(agent.getEmail()).get(0))).contains("An administrator needs to finish the setup");
    }

    @Test
    void acceptsHeaderResultsFromATrustedAuthservIdSetOnTheAdminSettingsPage() {
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of());
        settings.set(InboundEmailSettings.AGENT_REPLIES_TRUSTED_AUTHSERV_IDS, "mx.other.test, MX.Support.Example.com",
                InboundEmailSettings.GROUP);

        assertThat(process(agentEmail(agentAddress(ticket, agent))).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    @Test
    void rejectsHeaderResultsFromAnAuthservIdThatIsNotTrusted() {
        SenderAuthentication.Result forged =
                SenderAuthentication.fromAuthenticationResults("mx.attacker.test; dmarc=pass header.from=example.com");

        assertRejected(process(agentEmail(agentAddress(ticket, agent)).withAuthentication(forged)),
                InboundEmailService.REJECT_NOT_AUTHENTICATED);
    }

    @Test
    void acceptsSesVerdictsWithNoTrustedAuthservIdConfigured() {
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of());
        SenderAuthentication.Result ses = SenderAuthentication.fromSesReceipt(
                Map.of("spfVerdict", "PASS", "dkimVerdict", "PASS", "dmarcVerdict", "PASS")::get, agent.getEmail(), List.of());

        assertThat(process(agentEmail(agentAddress(ticket, agent)).withAuthentication(ses)).outcome())
                .isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    /** An SES notification of the agent's reply, with passing receipt verdicts. */
    private Map<String, Object> sesReply() throws Exception {
        String message = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of(
                "mail", Map.of(
                        "source", agent.getEmail(),
                        "commonHeaders", Map.of("from", List.of(agent.getEmail()),
                                "to", List.of(agentAddress(ticket, agent)), "subject", "RE: Printer on fire")),
                "receipt", Map.of(
                        "spfVerdict", Map.of("status", "PASS"),
                        "dkimVerdict", Map.of("status", "PASS"),
                        "dmarcVerdict", Map.of("status", "PASS")),
                "content", java.util.Base64.getEncoder().encodeToString(
                        "Content-Type: text/plain\r\n\r\nThe replacement ships Monday.".getBytes())));
        return SnsTestSigning.notification(message);
    }

    @Test
    void acceptsAReplyInASignedSesNotification() throws Exception {
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of());
        InboundMessage parsed = new SESInboundParser(SnsTestSigning.verifier()).parse(SnsTestSigning.sign(sesReply()));

        assertThat(process(parsed).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    @Test
    void rejectsAReplyInAnUnsignedSesNotificationAsAuthenticationNotConfigured() throws Exception {
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of());
        InboundMessage parsed = sesParser.parse(sesReply());

        assertRejected(process(parsed), InboundEmailService.REJECT_AUTHENTICATION_NOT_CONFIGURED);
    }

    @Test
    void acceptsAnUnauthenticatedReplyWhenAuthenticationIsNotRequired() {
        properties.getEmail().getAgentReplies().setRequireAuthentication(false);

        assertThat(process(agentEmail(agentAddress(ticket, agent)).withAuthentication(null)).outcome())
                .isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    static Stream<Arguments> forgedAddresses() {
        return Stream.of(
                Arguments.of("tampered MAC", (BiFunction<String, String[], String>) (address, ids) ->
                        address.replaceAll("\\.[a-f0-9]{16}@", ".0123456789abcdef@")),
                Arguments.of("another user id", (BiFunction<String, String[], String>) (address, ids) ->
                        address.replace(".a" + ids[1] + ".", ".a" + ids[2] + ".")),
                Arguments.of("another ticket id", (BiFunction<String, String[], String>) (address, ids) ->
                        address.replace("reply+" + ids[0] + ".", "reply+" + (Long.parseLong(ids[0]) + 1) + ".")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("forgedAddresses")
    void rejectsATamperedOrRepointedAddressWithoutANotice(String name, BiFunction<String, String[], String> forge)
            throws Exception {
        AgentProfile other = agent("other", false);
        long before = ticketCount();
        String address = forge.apply(agentAddress(ticket, agent),
                new String[] {String.valueOf(ticket.getId()), String.valueOf(agent.getId()), String.valueOf(other.getId())});

        assertRejected(process(agentEmail(address)), InboundEmailService.REJECT_INVALID_ADDRESS);
        assertThat(ticketCount()).isEqualTo(before);
        assertThat(noticesTo(agent.getEmail())).isEmpty();
        assertThat(noticesTo(other.getEmail())).isEmpty();
    }

    @Test
    void rejectsAReplyNamingAnAgentProfileThatDoesNotExistWithoutANotice() {
        String address = MessageIdUtil.buildAgentReplyTo(ticket.getId(), "999999999", SECRET, DOMAIN);

        assertRejected(process(agentEmail(address)), InboundEmailService.REJECT_UNKNOWN_USER);
        assertThat(outbox).isEmpty();
    }

    @Test
    void rejectsAReplyToATicketThatNoLongerExists() throws Exception {
        String address = MessageIdUtil.buildAgentReplyTo(ticket.getId() + 100000, String.valueOf(agent.getId()), SECRET, DOMAIN);

        ProcessResult result = process(agentEmail(address));

        assertThat(result.outcome()).isEqualTo(Outcome.REJECTED);
        assertThat(result.reason()).isEqualTo(InboundEmailService.REJECT_TICKET_NOT_FOUND);
        assertThat(noticesTo(agent.getEmail())).hasSize(1);
        assertThat(noticesTo(agent.getEmail()).get(0).getSubject()).isEqualTo("Your reply to #" + (ticket.getId() + 100000)
                + " did not post");
    }

    @Test
    void rejectsAReplyFromAnAgentWhoLostAccessToTheTicketsDepartment() throws Exception {
        properties.setVisibility("department");
        Department department = new Department();
        department.setName("Hardware " + unique);
        department = departments.save(department);
        Ticket stored = tickets.findById(ticket.getId()).orElseThrow();
        stored.setDepartment(department);
        tickets.save(stored);

        try {
            assertRejected(process(agentEmail(agentAddress(ticket, agent))), InboundEmailService.REJECT_NO_ACCESS);
            assertThat(noticesTo(agent.getEmail())).hasSize(1);
            // No link to a ticket the agent may no longer open.
            assertThat(text(noticesTo(agent.getEmail()).get(0))).doesNotContain("View ticket");

            // Back in the department, the same kind of reply posts.
            AgentProfile member = agents.findById(agent.getId()).orElseThrow();
            member.setDepartment(department);
            agents.save(member);
            assertThat(process(agentEmail(agentAddress(ticket, agent))).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        } finally {
            AgentProfile member = agents.findById(agent.getId()).orElseThrow();
            member.setDepartment(null);
            agents.save(member);
            Ticket cleared = tickets.findById(ticket.getId()).orElseThrow();
            cleared.setDepartment(null);
            tickets.save(cleared);
            departments.deleteById(department.getId());
        }
    }

    @Test
    void rejectsAReplyFromSomeoneWhoIsNoLongerStaff() {
        agent.setAgent(false);
        agent = agents.save(agent);

        assertRejected(process(agentEmail(agentAddress(ticket, agent))), InboundEmailService.REJECT_NO_ACCESS);
    }

    @Test
    void rejectsAReplyFromAnInactiveProfile() {
        agent.setActive(false);
        agent = agents.save(agent);

        assertRejected(process(agentEmail(agentAddress(ticket, agent))), InboundEmailService.REJECT_NO_ACCESS);
    }

    @Test
    void rejectsAReplyFromADomainThatIsNotAllowed() {
        properties.getEmail().getAgentReplies().setAllowedDomains(List.of("corp.example.net"));

        assertRejected(process(agentEmail(agentAddress(ticket, agent))), InboundEmailService.REJECT_DOMAIN_NOT_ALLOWED);

        settings.set(InboundEmailSettings.AGENT_REPLIES_ALLOWED_DOMAINS, "example.com, corp.example.net",
                InboundEmailSettings.GROUP);
        assertThat(process(agentEmail(agentAddress(ticket, agent))).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
    }

    static Stream<Arguments> quotedReplies() {
        return Stream.of(
                Arguments.of("gmail.txt", "I've reset the printer queue. Can you try again and let me know?\n\nDana"),
                Arguments.of("outlook.txt", "Hi Sam,\n\nThe replacement ships Monday.\n\nRegards,\nDana Agent"),
                Arguments.of("apple-macos.txt", "Will do, I'll send the label today."));
    }

    @ParameterizedTest
    @MethodSource("quotedReplies")
    void savesOnlyTheNewTextOfAnAgentReplyWithQuotedHistory(String fixture, String expected) {
        process(email(agent.getEmail(), agentAddress(ticket, agent), QuotedReplyTest.fixture(fixture), null, Map.of(),
                dmarcPass("example.com")));

        assertThat(replies(ticket)).extracting(Reply::getBody).containsExactly(expected);
    }

    @Test
    void savesOnlyTheNewMarkupOfAnHtmlOnlyAgentReply() {
        process(email(agent.getEmail(), agentAddress(ticket, agent), null, QuotedReplyTest.fixture("outlook.html"), Map.of(),
                dmarcPass("example.com")));

        String body = replies(ticket).get(0).getBody();
        assertThat(body).contains("<i>Monday</i>").doesNotContain("From:").doesNotContain("Reply above this line");
    }

    @Test
    void rejectsAnAgentReplyWithNothingAboveTheQuote() {
        InboundMessage belowTheQuote = email(agent.getEmail(), agentAddress(ticket, agent),
                "On Tue, Dec 9, 2026 at 10:15 AM Acme <x@y.test> wrote:\n> ##- Reply above this line -##\n> old", null,
                Map.of(), dmarcPass("example.com"));

        assertRejected(process(belowTheQuote), InboundEmailService.REJECT_EMPTY_BODY);
    }

    @Test
    void savesANoteReplyAsAnInternalNoteAndDoesNotMailTheCustomer() {
        settle();
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);

        ProcessResult result = process(email(agent.getEmail(), agentAddress(ticket, agent),
                "\n#note\nCustomer is on the legacy plan, check billing first.\n\n"
                        + "On Tue, Dec 9, 2026 at 10:15 AM Acme <x@y.test> wrote:\n> old", null, Map.of(), dmarcPass("example.com")));

        assertThat(result.internalNote()).isTrue();
        Reply reply = replies(ticket).get(0);
        assertThat(reply.isInternal()).isTrue();
        assertThat(reply.getBody()).isEqualTo("Customer is on the legacy plan, check billing first.");
        assertThat(reply.getAuthorEmail()).isEqualTo(agent.getEmail());
        settle();
        assertThat(mailFor(ticket)).isEmpty();
    }

    @Test
    void readsNoteFromTheFirstLineOfAnHtmlReply() {
        process(email(agent.getEmail(), agentAddress(ticket, agent), null,
                "<div>#NOTE<br>Check <b>billing</b> first.</div>", Map.of(), dmarcPass("example.com")));

        Reply reply = replies(ticket).get(0);
        assertThat(reply.isInternal()).isTrue();
        assertThat(reply.getBody()).isEqualTo("<div>Check <b>billing</b> first.</div>");
    }

    @Test
    void treatsNoteOnlyAsAnExactFirstLine() {
        process(email(agent.getEmail(), agentAddress(ticket, agent), "See #note below\n#note", null, Map.of(),
                dmarcPass("example.com")));

        assertThat(replies(ticket).get(0).isInternal()).isFalse();
    }

    @Test
    void passesProviderHostedAttachmentsOnForDownload() {
        InboundMessage withFile = new InboundMessage(agent.getEmail(), "Dana", agentAddress(ticket, agent), "RE: x",
                "Label attached.", null, null, null, null, Map.of(),
                List.of(new InboundAttachment("label.pdf", "application/pdf", 9L, null, "https://files.example/label.pdf")),
                dmarcPass("example.com"));

        ProcessResult result = process(withFile);

        assertThat(result.outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(result.pendingAttachmentDownloads()).extracting(InboundEmailService.PendingAttachment::name)
                .containsExactly("label.pdf");
    }

    @Test
    void ignoresAnOutOfOfficeReplyFromAnAgentWithoutANotice() {
        long before = ticketCount();
        InboundMessage outOfOffice = email(agent.getEmail(), agentAddress(ticket, agent),
                "I am out of the office until Monday.", null, Map.of("Auto-Submitted", "auto-replied"), null);

        ProcessResult result = process(outOfOffice);

        assertThat(result.outcome()).isEqualTo(Outcome.IGNORED);
        assertThat(replies(ticket)).isEmpty();
        assertThat(ticketCount()).isEqualTo(before);
        assertThat(outbox).isEmpty();
    }

    @Test
    void rateLimitsRejectionNoticesPerPerson() throws Exception {
        for (int i = 1; i <= 5; i++) {
            ProcessResult result = process(email("spoof" + i + "@evil.test", agentAddress(ticket, agent), "x", null, Map.of(),
                    dmarcPass("evil.test")));
            assertThat(result.reason()).isEqualTo(InboundEmailService.REJECT_SENDER_MISMATCH);
        }

        assertThat(noticesTo(agent.getEmail())).hasSize(3);
    }

    @Test
    void sendsNoRejectionNoticeWhenNoticesAreTurnedOff() throws Exception {
        settings.set(InboundEmailSettings.AGENT_REPLIES_NOTIFY_ON_REJECTION, "0", InboundEmailSettings.GROUP);

        assertRejected(process(email("x@evil.test", agentAddress(ticket, agent), "x", null, Map.of(), dmarcPass("evil.test"))),
                InboundEmailService.REJECT_SENDER_MISMATCH);
        assertThat(noticesTo(agent.getEmail())).isEmpty();
    }

    @Test
    void takesTodaysPathForAnAgentAddressWhileTheFeatureIsOff() {
        properties.getEmail().getAgentReplies().setEnabled(false);
        long before = ticketCount();

        ProcessResult result = process(agentEmail(agentAddress(ticket, agent)));
        createdTickets.add(result.ticketId());

        // Exactly as before this feature: an unrecognised address opens a ticket.
        assertThat(result.outcome()).isEqualTo(Outcome.CREATED_NEW);
        assertThat(ticketCount()).isEqualTo(before + 1);
        assertThat(replies(ticket)).isEmpty();
    }

    @Test
    void letsTheAdminSettingSwitchAgentRepliesOnOverConfiguration() {
        properties.getEmail().getAgentReplies().setEnabled(false);
        settings.set(InboundEmailSettings.AGENT_REPLIES_ENABLED, "1", InboundEmailSettings.GROUP);

        assertThat(process(agentEmail(agentAddress(ticket, agent))).outcome()).isEqualTo(Outcome.REPLIED_TO_EXISTING);
        assertThat(replies(ticket)).hasSize(1);
    }

    @Test
    void leavesAResolvedTicketResolvedAfterAnAgentReplyByDefault() {
        ticketService.changeStatus(ticket.getId(), TicketStatus.RESOLVED, agent.getEmail());

        process(agentEmail(agentAddress(ticket, agent)));

        assertThat(tickets.findById(ticket.getId()).orElseThrow().getStatus()).isEqualTo(TicketStatus.RESOLVED);
    }
}
