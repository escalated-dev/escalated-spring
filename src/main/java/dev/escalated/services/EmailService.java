package dev.escalated.services;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.services.email.MailRecipient;
import dev.escalated.services.email.MessageIdUtil;
import dev.escalated.services.email.TicketMail;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.io.UnsupportedEncodingException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

@Service
public class EmailService {
    @org.springframework.beans.factory.annotation.Autowired
    private dev.escalated.security.TicketAccess access;

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    private final JavaMailSender mailSender;
    private final TemplateEngine templateEngine;
    private final EscalatedProperties properties;

    public EmailService(
            JavaMailSender mailSender,
            TemplateEngine templateEngine,
            EscalatedProperties properties) {
        this.mailSender = mailSender;
        this.templateEngine = templateEngine;
        this.properties = properties;
    }

    public void sendTicketCreatedNotification(Ticket ticket) {
        Context context = new Context();
        context.setVariable("ticket", ticket);
        context.setVariable("ticketUrl", "/escalated/tickets/" + ticket.getId());

        String htmlContent = templateEngine.process("email/ticket-created", context);
        String messageId = MessageIdUtil.buildMessageId(
                ticket.getId(), null, emailDomain());
        sendEmail(requester(ticket), "Ticket Created: " + ticket.getSubject(),
                htmlContent, messageId, null, ticket.getId());
    }

    public void sendReplyNotification(Ticket ticket, Reply reply) {
        if (reply.isInternal()) {
            return;
        }
        if (access != null
                && access.enabled()
                && !"agent".equals(reply.getAuthorType())
                && (ticket.getAssignedAgent() == null
                        || !access.canReceiveStaff(
                                ticket.getId(), ticket.getAssignedAgent().getId()))) {
            return;
        }
        Context context = new Context();
        context.setVariable("ticket", ticket);
        context.setVariable("reply", reply);

        String htmlContent = templateEngine.process("email/ticket-reply", context);
        MailRecipient recipient = "agent".equals(reply.getAuthorType())
                ? requester(ticket)
                : (ticket.getAssignedAgent() != null
                        ? MailRecipient.staff(ticket.getAssignedAgent().getEmail(), ticket.getAssignedAgent().getName(),
                                ticket.getAssignedAgent().getId())
                        : null);

        if (recipient != null && recipient.email() != null) {
            // Reply Message-ID includes reply id; References points back
            // to the ticket-root Message-ID so clients thread correctly.
            String replyMessageId = MessageIdUtil.buildMessageId(
                    ticket.getId(), reply.getId(), emailDomain());
            String rootMessageId = MessageIdUtil.buildMessageId(
                    ticket.getId(), null, emailDomain());
            sendEmail(recipient, "Re: " + ticket.getSubject(), htmlContent,
                    replyMessageId, rootMessageId, ticket.getId());
        }
    }

    public void sendSatisfactionSurvey(Ticket ticket, String surveyUrl) {
        Context context = new Context();
        context.setVariable("ticket", ticket);
        context.setVariable("surveyUrl", surveyUrl);

        String htmlContent = templateEngine.process("email/satisfaction-survey", context);
        sendEmail(requester(ticket), "How was your experience?",
                htmlContent, null, null, ticket.getId());
    }

    /**
     * Sends one ticket notification (see {@code TicketMailNotifier}): to its one recipient, as
     * plain text and HTML, with the ticket's threading headers and the recipient's signed
     * Reply-To. A failure is logged and reported as {@code false}; it never throws, so one bad
     * address does not stop the other recipients.
     */
    public boolean sendTicketNotification(TicketMail mail) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setTo(address(mail.to()));
            applyFrom(helper);
            helper.setSubject(mail.subject());
            helper.setText(mail.content().text(), renderTicketNotification(mail));

            message.setHeader("X-Escalated-Ticket-Id", String.valueOf(mail.ticketId()));
            String root = MessageIdUtil.buildMessageId(mail.ticketId(), null, emailDomain());
            TicketMail.Threading thread = mail.threading();
            if (thread.anchor()) {
                message.setHeader("Message-ID", root);
            } else {
                if (thread.replyId() != null) {
                    message.setHeader("Message-ID",
                            MessageIdUtil.buildMessageId(mail.ticketId(), thread.replyId(), emailDomain()));
                }
                message.setHeader("In-Reply-To", root);
                message.setHeader("References", root);
            }
            if (thread.autoGenerated()) {
                // RFC 3834: out-of-office responders must not answer (and reopen) the ticket.
                message.setHeader("Auto-Submitted", "auto-generated");
            }
            String replyTo = replyToFor(mail.ticketId(), mail.to());
            if (replyTo != null) {
                helper.setReplyTo(replyTo);
            }

            mailSender.send(message);
            return true;
        } catch (MessagingException | UnsupportedEncodingException | RuntimeException ex) {
            // RuntimeException covers the mail sender's MailException and a template that fails to render.
            log.error("Failed to send the {} email for ticket {}: {}", mail.kind(), mail.reference(), ex.getMessage());
            return false;
        }
    }

    /**
     * The signed Reply-To ({@code reply+{ticketId}.{hmac8}@domain}) for one recipient of a
     * ticket email, or null when no inbound secret is configured. Every recipient gets the
     * ticket's address for now; the recipient is passed so an agent's address can be bound to
     * that agent without changing the callers.
     */
    public String replyToFor(long ticketId, MailRecipient recipient) {
        String secret = emailInboundSecret();
        if (secret.isEmpty()) {
            return null;
        }
        return MessageIdUtil.buildReplyTo(ticketId, secret, emailDomain());
    }

    private String renderTicketNotification(TicketMail mail) {
        Context context = new Context();
        context.setVariable("reference", mail.reference());
        context.setVariable("content", mail.content());
        return templateEngine.process("email/ticket-notification", context);
    }

    private static InternetAddress address(MailRecipient recipient) throws UnsupportedEncodingException {
        String name = recipient.name();
        return name == null || name.isBlank()
                ? new InternetAddress(recipient.email(), null, "UTF-8")
                : new InternetAddress(recipient.email(), name, "UTF-8");
    }

    private void applyFrom(MimeMessageHelper helper) throws MessagingException {
        String from = properties.getEmail().getFromAddress();
        if (from != null && !from.isBlank()) {
            helper.setFrom(from.trim());
        }
    }

    private static MailRecipient requester(Ticket ticket) {
        return MailRecipient.requester(ticket.getRequesterEmail(), ticket.getRequesterName());
    }

    /**
     * Internal: send a MIME message with canonical threading + Reply-To
     * headers. {@code messageId} is the header to set; {@code threadRoot}
     * (nullable) is the In-Reply-To / References anchor for replies.
     * {@code ticketId} is used to compute the signed Reply-To so the
     * inbound provider webhook can verify ticket identity independently
     * of the Message-ID / In-Reply-To chain.
     */
    private void sendEmail(MailRecipient to, String subject, String htmlContent,
                           String messageId, String threadRoot, long ticketId) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
            helper.setTo(to.email());
            applyFrom(helper);
            helper.setSubject(subject);
            helper.setText(htmlContent, true);

            if (messageId != null) {
                message.setHeader("Message-ID", messageId);
            }
            if (threadRoot != null) {
                message.setHeader("In-Reply-To", threadRoot);
                message.setHeader("References", threadRoot);
            }

            // Signed Reply-To so the inbound webhook can verify ticket
            // identity even when clients strip the Message-ID chain.
            String replyTo = replyToFor(ticketId, to);
            if (replyTo != null) {
                helper.setReplyTo(replyTo);
            }

            mailSender.send(message);
        } catch (MessagingException ex) {
            log.error("Failed to send email to {}: {}", to.email(), ex.getMessage());
        }
    }

    private String emailDomain() {
        String domain = properties.getEmail().getDomain();
        return (domain == null || domain.isBlank()) ? "localhost" : domain;
    }

    private String emailInboundSecret() {
        String secret = properties.getEmail().getInboundSecret();
        return secret == null ? "" : secret;
    }
}
