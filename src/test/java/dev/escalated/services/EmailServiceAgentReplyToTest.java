package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.email.MailRecipient;
import dev.escalated.services.email.MessageIdUtil;
import dev.escalated.services.email.QuotedReply;
import dev.escalated.services.email.TicketMail;
import dev.escalated.services.email.TicketMail.Kind;
import dev.escalated.services.email.TicketMail.Threading;
import dev.escalated.services.email.TicketMailContent;
import dev.escalated.services.email.TicketMailContent.Audience;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

/**
 * The Reply-To, reply marker and hint {@link EmailService} puts on a ticket email, and the notice
 * that tells a staff member their emailed reply did not post.
 */
class EmailServiceAgentReplyToTest {

    private static final String SECRET = "test-secret-for-hmac";

    private JavaMailSender mailSender;
    private EscalatedProperties properties;
    private EmailService service;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        Session session = Session.getInstance(new Properties());
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(session));

        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine templates = new SpringTemplateEngine();
        templates.setTemplateResolver(resolver);

        properties = new EscalatedProperties();
        properties.getEmail().setDomain("support.example.com");
        properties.getEmail().setInboundSecret(SECRET);
        service = new EmailService(mailSender, templates, properties);
    }

    private static TicketMail mail(MailRecipient to) {
        Audience audience = to.agent() ? Audience.AGENT : Audience.REQUESTER;
        return new TicketMail(Kind.TICKET_REPLY, 42L, "ESC-000042", to,
                TicketMailContent.replySubject("ESC-000042", "Help"),
                TicketMailContent.reply("ESC-000042", "Help", "Thanks", audience, true,
                        "https://support.example.com/escalated/agent/tickets/ESC-000042"),
                Threading.reply(9L, false));
    }

    private MimeMessage send(MailRecipient to) throws Exception {
        service.sendTicketNotification(mail(to));
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());
        return EmailServiceTicketNotificationTest.asSent(captor.getValue());
    }

    private static String replyTo(MimeMessage message) throws Exception {
        return message.getReplyTo() == null ? null : ((InternetAddress) message.getReplyTo()[0]).getAddress();
    }

    private static String part(Part part, String type) throws Exception {
        if (part.isMimeType(type)) {
            return (String) part.getContent();
        }
        List<String> out = new ArrayList<>();
        if (part.getContent() instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart child = multipart.getBodyPart(i);
                out.add(part(child, type));
            }
        }
        return String.join("", out);
    }

    @Test
    void underTheDefaultsStaffGetTheTicketsAddressAndNoMarkerOrHint() throws Exception {
        MimeMessage message = send(MailRecipient.staff("agent@example.com", "Ada", 7L));

        assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(42L);
        assertThat(part(message, "text/plain")).doesNotContain(QuotedReply.markerLine())
                .doesNotContain(EmailService.AGENT_REPLY_HINT);
        assertThat(part(message, "text/html")).doesNotContain(QuotedReply.markerLine());
    }

    @Test
    void withAgentRepliesOnAStaffRecipientGetsAnAddressBoundToThem() throws Exception {
        properties.getEmail().getAgentReplies().setEnabled(true);

        MimeMessage message = send(MailRecipient.staff("agent@example.com", "Ada", 7L));

        assertThat(MessageIdUtil.verifyAgentReplyTo(replyTo(message), SECRET))
                .contains(new MessageIdUtil.AgentReplyTarget(42L, "7"));
        String text = part(message, "text/plain");
        assertThat(text).startsWith(QuotedReply.markerLine() + "\n\n" + EmailService.AGENT_REPLY_HINT + "\n\n");
        assertThat(part(message, "text/html")).contains(QuotedReply.markerLine(), EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void withAgentRepliesOnTheRequesterKeepsTheTicketsAddressButSeesTheMarker() throws Exception {
        properties.getEmail().getAgentReplies().setEnabled(true);

        MimeMessage message = send(MailRecipient.requester("alice@example.com", null));

        assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(42L);
        assertThat(part(message, "text/plain")).startsWith(QuotedReply.markerLine())
                .doesNotContain(EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void aStaffMemberWhoIsTheRequesterKeepsTheTicketsAddress() throws Exception {
        properties.getEmail().getAgentReplies().setEnabled(true);

        MailRecipient staffRequester = MailRecipient.staff("alice@example.com", "Alice", 7L).requesterIf("Alice@Example.com");
        MimeMessage message = send(staffRequester);

        assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(42L);
        assertThat(part(message, "text/plain")).doesNotContain(EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void aStaffRecipientWithoutAProfileKeepsTheTicketsAddress() throws Exception {
        properties.getEmail().getAgentReplies().setEnabled(true);

        MimeMessage message = send(MailRecipient.staff("agent@example.com", "Ada", null));

        assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(42L);
    }

    @Test
    void withoutAnInboundSecretThereIsNoReplyToAndNoAgentAddress() throws Exception {
        properties.getEmail().setInboundSecret("");
        properties.getEmail().getAgentReplies().setEnabled(true);

        MimeMessage message = send(MailRecipient.staff("agent@example.com", "Ada", 7L));

        assertThat(message.getHeader("Reply-To")).isNull();
        assertThat(part(message, "text/plain")).doesNotContain(EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void strippingRequesterRepliesAloneAddsTheMarkerButNoAgentAddress() throws Exception {
        properties.getEmail().setStripQuotedRequesterReplies(true);

        MimeMessage message = send(MailRecipient.staff("agent@example.com", "Ada", 7L));

        assertThat(MessageIdUtil.verifyReplyTo(replyTo(message), SECRET)).contains(42L);
        assertThat(part(message, "text/plain")).startsWith(QuotedReply.markerLine())
                .doesNotContain(EmailService.AGENT_REPLY_HINT);
    }

    @Test
    void theRejectionNoticeGoesToTheStoredAddressWithoutAReplyTo() throws Exception {
        assertThat(service.sendAgentReplyRejected("dana@example.com", "Dana", "ESC-000042", "sender_mismatch",
                "https://support.example.com/escalated/agent/tickets/ESC-000042")).isTrue();

        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());
        MimeMessage notice = EmailServiceTicketNotificationTest.asSent(captor.getValue());
        assertThat(((InternetAddress) notice.getAllRecipients()[0]).getAddress()).isEqualTo("dana@example.com");
        assertThat(notice.getSubject()).isEqualTo("Your reply to ESC-000042 did not post");
        assertThat(notice.getHeader("Auto-Submitted")[0]).isEqualTo("auto-generated");
        assertThat(notice.getHeader("Reply-To")).isNull();
        assertThat(part(notice, "text/plain")).contains("does not match your account",
                "View ticket: https://support.example.com/escalated/agent/tickets/ESC-000042");
    }

    @Test
    void eachReasonANoticeIsSentForHasItsOwnExplanation() {
        List<String> reasons = List.of("ticket_not_found", "sender_mismatch",
                "domain_not_allowed", "not_authenticated", "authentication_not_configured", "no_access", "empty_body");
        List<String> texts = reasons.stream().map(EmailService::rejectionReason).toList();

        assertThat(texts).doesNotHaveDuplicates().allSatisfy(text -> assertThat(text).isNotBlank());
        assertThat(EmailService.rejectionReason("authentication_not_configured"))
                .contains("An administrator needs to finish the setup");
    }
}
