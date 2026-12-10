package dev.escalated.services;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.services.email.InboundEmailSettings;
import dev.escalated.services.email.MailRecipient;
import dev.escalated.services.email.MessageIdUtil;
import dev.escalated.services.email.QuotedReply;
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

    /** The line a staff member's copy carries while their Reply-To is bound to them. */
    public static final String AGENT_REPLY_HINT =
            "Reply to this email to answer the customer, or start with #note for an internal note.";

    private final JavaMailSender mailSender;
    private final TemplateEngine templateEngine;
    private final EscalatedProperties properties;
    private final InboundEmailSettings replySettings;

    public EmailService(
            JavaMailSender mailSender,
            TemplateEngine templateEngine,
            EscalatedProperties properties) {
        this(mailSender, templateEngine, properties, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public EmailService(
            JavaMailSender mailSender,
            TemplateEngine templateEngine,
            EscalatedProperties properties,
            InboundEmailSettings replySettings) {
        this.mailSender = mailSender;
        this.templateEngine = templateEngine;
        this.properties = properties;
        this.replySettings = replySettings != null ? replySettings : InboundEmailSettings.fromProperties(properties);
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
                                ticket.getAssignedAgent().getId()).requesterIf(ticket.getRequesterEmail())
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
            String replyTo = replyToFor(mail.ticketId(), mail.to());
            // The marker and the hint lead the message only while something reads them, so mail
            // is unchanged for installs that use neither reply-by-email option.
            String marker = replySettings.replyMarkerEnabled() ? QuotedReply.markerLine() : null;
            String hint = usesAgentReplyAddress(mail.to()) ? AGENT_REPLY_HINT : null;
            helper.setText(leadingLines(marker, hint) + mail.content().text(), renderTicketNotification(mail, marker, hint));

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
     * The signed Reply-To for one recipient of a ticket email, or null when no inbound secret is
     * configured. While agent replies by email are on, a staff member who is not the ticket's
     * requester gets an address bound to them ({@code reply+{ticketId}.a{agentId}.{mac16}@domain},
     * see {@link MessageIdUtil#buildAgentReplyTo}); everyone else, and everyone while the option is
     * off, gets the ticket's address ({@code reply+{ticketId}.{hmac8}@domain}).
     */
    public String replyToFor(long ticketId, MailRecipient recipient) {
        String secret = emailInboundSecret();
        if (secret.isEmpty()) {
            return null;
        }
        String agentAddress = agentReplyAddress(ticketId, recipient);
        return agentAddress != null ? agentAddress : MessageIdUtil.buildReplyTo(ticketId, secret, emailDomain());
    }

    /** Whether this recipient's copy carries a Reply-To bound to them, so their reply posts as them. */
    public boolean usesAgentReplyAddress(MailRecipient recipient) {
        return isAgentRecipient(recipient) && replySettings.agentRepliesActive();
    }

    private String agentReplyAddress(long ticketId, MailRecipient recipient) {
        if (!usesAgentReplyAddress(recipient)) {
            return null;
        }
        return MessageIdUtil.buildAgentReplyTo(ticketId, String.valueOf(recipient.agentId()), emailInboundSecret(),
                emailDomain());
    }

    private static boolean isAgentRecipient(MailRecipient recipient) {
        return recipient != null && recipient.agent() && !recipient.requester() && recipient.agentId() != null;
    }

    /**
     * Tells a staff member that their emailed reply did not post, and why (see
     * docs/agent-email-replies.md). Sent only to the address stored on their profile, never to the
     * From address of the rejected message; marked {@code Auto-Submitted: auto-generated} so an
     * out-of-office responder does not answer it, and with no signed Reply-To, so replying to it
     * cannot post on a ticket. A failure is logged and reported as {@code false}.
     *
     * @param reason one of the {@code InboundEmailService.REJECT_*} codes that send a notice
     * @param ticketUrl the ticket's agent page, or null
     */
    public boolean sendAgentReplyRejected(String storedEmail, String name, String reference, String reason,
                                          String ticketUrl) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setTo(address(MailRecipient.staff(storedEmail, name, null)));
            applyFrom(helper);
            helper.setSubject("Your reply to " + reference + " did not post");
            StringBuilder text = new StringBuilder()
                    .append("Your emailed reply to ticket ").append(reference).append(" did not post: ")
                    .append(rejectionReason(reason)).append("\n\n")
                    .append("Open the ticket to reply there instead.\n");
            if (ticketUrl != null) {
                text.append("\nView ticket: ").append(ticketUrl).append('\n');
            }
            helper.setText(text.toString(), false);
            message.setHeader("Auto-Submitted", "auto-generated");
            mailSender.send(message);
            return true;
        } catch (MessagingException | UnsupportedEncodingException | RuntimeException ex) {
            log.error("Failed to send the agent reply rejection notice for {}: {}", reference, ex.getMessage());
            return false;
        }
    }

    /** The reason as the notice words it, as escalated-laravel's {@code agent_reply_rejected.reasons}. */
    static String rejectionReason(String reason) {
        return switch (reason == null ? "" : reason) {
            case "sender_mismatch" -> "it was sent from an address that does not match your account.";
            case "not_authenticated" -> "your mail server did not prove the message came from your domain "
                    + "(DMARC, or SPF and DKIM, did not pass).";
            case "authentication_not_configured" -> "sender checks for replies by email are not set up yet. "
                    + "An administrator needs to finish the setup under Settings > Replies by Email.";
            case "domain_not_allowed" -> "replies by email are not accepted from your email domain.";
            case "no_access" -> "you no longer have access to this ticket.";
            case "ticket_not_found" -> "the ticket no longer exists.";
            case "empty_body" -> "no new text was found above the quoted message.";
            default -> "it could not be accepted.";
        };
    }

    private static String leadingLines(String marker, String hint) {
        StringBuilder out = new StringBuilder();
        if (marker != null) {
            out.append(marker).append("\n\n");
        }
        if (hint != null) {
            out.append(hint).append("\n\n");
        }
        return out.toString();
    }

    private String renderTicketNotification(TicketMail mail, String marker, String hint) {
        Context context = new Context();
        context.setVariable("reference", mail.reference());
        context.setVariable("content", mail.content());
        context.setVariable("marker", marker);
        context.setVariable("hint", hint);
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
