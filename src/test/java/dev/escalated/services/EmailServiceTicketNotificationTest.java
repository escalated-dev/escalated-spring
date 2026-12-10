package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.email.MailRecipient;
import dev.escalated.services.email.MessageIdUtil;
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
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

/**
 * {@link EmailService#sendTicketNotification}: one recipient per message, the ticket's threading
 * headers, the signed Reply-To, and a plain-text and an HTML part rendered from the real
 * template.
 */
public class EmailServiceTicketNotificationTest {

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
        properties.getEmail().setInboundSecret("test-secret-for-hmac");
        service = new EmailService(mailSender, templates, properties);
    }

    private static TicketMail mail(MailRecipient to, Threading threading, String body) {
        return new TicketMail(Kind.TICKET_REPLY, 42L, "ESC-000042", to,
                TicketMailContent.replySubject("ESC-000042", "Help"),
                TicketMailContent.reply("ESC-000042", "Help", body, Audience.AGENT, true,
                        "https://support.example.com/escalated/agent/tickets/ESC-000042"),
                threading);
    }

    private MimeMessage sent() throws Exception {
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());
        return asSent(captor.getValue());
    }

    /**
     * The message as Spring's {@code JavaMailSenderImpl} sends it: the MIME headers are written
     * ({@code saveChanges}) and an explicitly set Message-ID is put back afterwards.
     */
    public static MimeMessage asSent(MimeMessage message) throws Exception {
        String messageId = message.getHeader("Message-ID") == null ? null : message.getHeader("Message-ID")[0];
        message.saveChanges();
        if (messageId != null) {
            message.setHeader("Message-ID", messageId);
        }
        return message;
    }

    private static List<String> parts(Part part, String type) throws Exception {
        List<String> out = new ArrayList<>();
        if (part.isMimeType(type)) {
            out.add((String) part.getContent());
        } else if (part.getContent() instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart child = multipart.getBodyPart(i);
                out.addAll(parts(child, type));
            }
        }
        return out;
    }

    @Test
    void aReplyEmailGoesToOneRecipientWithReplyThreadingAndSignedReplyTo() throws Exception {
        MailRecipient agent = MailRecipient.staff("agent@example.com", "Ada Agent", 7L);

        assertThat(service.sendTicketNotification(mail(agent, Threading.reply(9L, false), "Thanks"))).isTrue();

        MimeMessage message = sent();
        assertThat(message.getAllRecipients()).hasSize(1);
        InternetAddress to = (InternetAddress) message.getAllRecipients()[0];
        assertThat(to.getAddress()).isEqualTo("agent@example.com");
        assertThat(to.getPersonal()).isEqualTo("Ada Agent");
        assertThat(message.getSubject()).isEqualTo("Re: [ESC-000042] Help");
        assertThat(message.getHeader("Message-ID")[0]).isEqualTo("<ticket-42-reply-9@support.example.com>");
        assertThat(message.getHeader("In-Reply-To")[0]).isEqualTo("<ticket-42@support.example.com>");
        assertThat(message.getHeader("References")[0]).isEqualTo("<ticket-42@support.example.com>");
        assertThat(message.getHeader("Auto-Submitted")).isNull();
        assertThat(message.getHeader("X-Escalated-Ticket-Id")[0]).isEqualTo("42");
        String replyTo = ((InternetAddress) message.getReplyTo()[0]).getAddress();
        assertThat(replyTo).matches("reply\\+42\\.[a-f0-9]{8}@support\\.example\\.com");
        assertThat(MessageIdUtil.verifyReplyTo(replyTo, "test-secret-for-hmac")).contains(42L);
    }

    @Test
    void theFirstEmailIsTheThreadRootAndMachineWrittenMailIsMarked() throws Exception {
        MailRecipient requester = MailRecipient.requester("alice@example.com", null);

        service.sendTicketNotification(mail(requester, Threading.root(), "x"));

        MimeMessage message = sent();
        assertThat(message.getHeader("Message-ID")[0]).isEqualTo("<ticket-42@support.example.com>");
        assertThat(message.getHeader("In-Reply-To")).isNull();
        assertThat(message.getHeader("Auto-Submitted")[0]).isEqualTo("auto-generated");
    }

    @Test
    void laterEmailsReferenceTheRootWithoutAMessageIdOfTheirOwn() throws Exception {
        service.sendTicketNotification(mail(MailRecipient.staff("a@example.com", null, 1L), Threading.follow(), "x"));

        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());
        MimeMessage message = captor.getValue();
        // The mailer picks this message's own Message-ID.
        assertThat(message.getHeader("Message-ID")).isNull();
        assertThat(message.getHeader("In-Reply-To")[0]).isEqualTo("<ticket-42@support.example.com>");
        assertThat(message.getHeader("References")[0]).isEqualTo("<ticket-42@support.example.com>");
        assertThat(message.getHeader("Auto-Submitted")[0]).isEqualTo("auto-generated");
    }

    @Test
    void noReplyToWithoutAnInboundSecret() throws Exception {
        properties.getEmail().setInboundSecret("");

        service.sendTicketNotification(mail(MailRecipient.requester("alice@example.com", null), Threading.root(), "x"));

        assertThat(sent().getHeader("Reply-To")).isNull();
        assertThat(service.replyToFor(42L, MailRecipient.requester("alice@example.com", null))).isNull();
    }

    @Test
    void theFromAddressIsUsedWhenConfigured() throws Exception {
        properties.getEmail().setFromAddress("support@example.com");

        service.sendTicketNotification(mail(MailRecipient.requester("alice@example.com", null), Threading.root(), "x"));

        assertThat(((InternetAddress) sent().getFrom()[0]).getAddress()).isEqualTo("support@example.com");
    }

    @Test
    void bothPartsCarryTheTextAndTheHtmlPartEscapesIt() throws Exception {
        service.sendTicketNotification(mail(MailRecipient.staff("a@example.com", null, 1L), Threading.follow(),
                "<p>Is 2 &lt; 3 &amp; \"ok\"?</p><img src=x onerror=alert(1)>"));

        MimeMessage message = sent();
        String text = String.join("", parts(message, "text/plain"));
        String html = String.join("", parts(message, "text/html"));

        assertThat(text).contains("The customer has replied to ticket ESC-000042.", "Is 2 < 3 & \"ok\"?",
                "View ticket: https://support.example.com/escalated/agent/tickets/ESC-000042");
        assertThat(html).contains("The customer has replied to ticket ESC-000042.")
                .contains("Is 2 &lt; 3 &amp; &quot;ok&quot;?")
                .contains("href=\"https://support.example.com/escalated/agent/tickets/ESC-000042\"")
                .doesNotContain("<img", "onerror");
    }

    @Test
    void aFailedDeliveryIsReportedNotThrown() {
        doThrow(new MailSendException("refused")).when(mailSender).send(any(MimeMessage.class));

        assertThat(service.sendTicketNotification(
                mail(MailRecipient.requester("alice@example.com", null), Threading.root(), "x"))).isFalse();
    }
}
