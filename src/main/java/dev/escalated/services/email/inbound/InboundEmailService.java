package dev.escalated.services.email.inbound;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Contact;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.security.AccessControl;
import dev.escalated.security.TicketAccess;
import dev.escalated.services.EmailService;
import dev.escalated.services.TicketService;
import dev.escalated.services.email.InboundEmailSettings;
import dev.escalated.services.email.InboundEmailSettings.ReplyKind;
import dev.escalated.services.email.MessageIdUtil;
import dev.escalated.services.email.MessageIdUtil.AgentReplyTarget;
import dev.escalated.services.email.QuotedReply;
import dev.escalated.services.email.SenderAuthentication;
import dev.escalated.ui.UiRoutes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the full inbound email pipeline:
 * <pre>parser output → router resolution → reply-on-existing or
 * create-new-ticket</pre>
 *
 * <p>Called from {@link dev.escalated.controllers.InboundEmailController}
 * after the parser normalizes the provider payload. Mirrors the
 * NestJS reference {@code InboundRouterService} and the .NET
 * {@code InboundEmailService}.
 *
 * <p>Agent reply by email (off by default, see docs/agent-email-replies.md):
 * a message sent to a staff member's own signed Reply-To
 * ({@code reply+{ticket}.a{agent}.{mac}@{domain}}) is handled by
 * {@link #processAgentReply}. It posts on the ticket as that staff member or
 * is rejected, and never opens a ticket.
 *
 * <p>Attachment persistence is out of scope here: provider-hosted
 * attachments (Mailgun) carry their {@code downloadUrl} through to
 * {@link ProcessResult#pendingAttachmentDownloads()} so a follow-up
 * worker can fetch + persist out-of-band.
 */
@Service
public class InboundEmailService {

    // Why an agent's emailed reply was refused, in the order they are checked. Same codes as
    // escalated-laravel's InboundEmailService::REJECT_*.
    public static final String REJECT_INVALID_ADDRESS = "invalid_address";
    public static final String REJECT_UNKNOWN_USER = "unknown_user";
    public static final String REJECT_TICKET_NOT_FOUND = "ticket_not_found";
    public static final String REJECT_SENDER_MISMATCH = "sender_mismatch";
    public static final String REJECT_NO_ACCESS = "no_access";
    public static final String REJECT_DOMAIN_NOT_ALLOWED = "domain_not_allowed";
    public static final String REJECT_NOT_AUTHENTICATED = "not_authenticated";
    /** Header-based sender results, but no trusted authserv-id configured. */
    public static final String REJECT_AUTHENTICATION_NOT_CONFIGURED = "authentication_not_configured";
    public static final String REJECT_EMPTY_BODY = "empty_body";

    /** Rejections that send no notice: the address does not prove who the user is. */
    private static final Set<String> SILENT_REJECTIONS = Set.of(REJECT_INVALID_ADDRESS, REJECT_UNKNOWN_USER);

    /** A first line of exactly this (any case) makes an agent's emailed reply an internal note. */
    public static final String NOTE_COMMAND = "#note";

    private static final Pattern LINE_BREAK = Pattern.compile("\\r\\n|\\r|\\n");
    private static final Pattern HTML_LINE_BREAK = Pattern.compile("(?i)<br\\s*/?>|</(p|div|li|h[1-6])>");
    private static final Pattern HTML_NOTE_COMMAND = Pattern.compile("(?i)#note\\s*(<br\\s*/?>)?");

    private static final Logger log = LoggerFactory.getLogger(InboundEmailService.class);

    private final InboundEmailRouter router;
    private final TicketService ticketService;
    private final InboundEmailSettings replySettings;
    private final AgentProfileRepository agents;
    private final TicketRepository tickets;
    private final ObjectProvider<TicketAccess> access;
    private final ObjectProvider<AccessControl> accessControl;
    private final ObjectProvider<EmailService> email;
    private final ObjectProvider<UiRoutes> routes;
    private final AgentReplyNoticeLimiter noticeLimiter;
    private final EscalatedProperties properties;
    private InboundDeliveries deliveries;

    @Autowired
    void setDeliveries(InboundDeliveries deliveries) {
        this.deliveries = deliveries;
    }

    /** Without agent reply by email: requester replies and new tickets only. */
    public InboundEmailService(InboundEmailRouter router, TicketService ticketService) {
        this.router = router;
        this.ticketService = ticketService;
        this.replySettings = null;
        this.agents = null;
        this.tickets = null;
        this.access = null;
        this.accessControl = null;
        this.email = null;
        this.routes = null;
        this.noticeLimiter = null;
        this.properties = null;
    }

    @Autowired
    public InboundEmailService(
            InboundEmailRouter router,
            TicketService ticketService,
            InboundEmailSettings replySettings,
            AgentProfileRepository agents,
            TicketRepository tickets,
            ObjectProvider<TicketAccess> access,
            ObjectProvider<AccessControl> accessControl,
            ObjectProvider<EmailService> email,
            ObjectProvider<UiRoutes> routes,
            AgentReplyNoticeLimiter noticeLimiter,
            EscalatedProperties properties) {
        this.router = router;
        this.ticketService = ticketService;
        this.replySettings = replySettings;
        this.agents = agents;
        this.tickets = tickets;
        this.access = access;
        this.accessControl = accessControl;
        this.email = email;
        this.routes = routes;
        this.noticeLimiter = noticeLimiter;
        this.properties = properties;
    }

    /**
     * Process a parsed inbound message. Returns a {@link ProcessResult}
     * carrying the outcome (matched + reply id, created new ticket
     * id, skipped, or an agent reply rejected or ignored).
     *
     * <p>A message to a staff member's own Reply-To is handled by
     * {@link #processAgentReply} while agent replies by email are on.
     * Otherwise a matched thread becomes a reply only when the sender is
     * the ticket's requester; the reply is posted as the requester and
     * reopens a resolved or closed ticket as {@code reopen_on_requester_reply}
     * says (by default always). Anyone else gets a new ticket of their own,
     * and the matched ticket is left untouched.
     */
    public ProcessResult process(InboundMessage message) {
        return deliveries == null ? route(message) : deliveries.once(message, () -> route(message));
    }

    private ProcessResult route(InboundMessage message) {
        String agentAddress = agentReplyAddress(message);
        if (agentAddress != null) {
            return processAgentReply(message, agentAddress);
        }

        Optional<Ticket> ticketMatch = router.resolveTicket(message);

        // A thread match alone is not enough: the sender must also be the
        // ticket's requester, and the author is always taken from the
        // ticket, never from the unauthenticated From header.
        if (ticketMatch.isPresent() && isFromRequester(ticketMatch.get(), message)) {
            Ticket ticket = ticketMatch.get();
            Reply reply = ticketService.addReply(
                    ticket.getId(),
                    requesterReplyBody(message),
                    ticket.getRequesterName(),
                    ticket.getRequesterEmail(),
                    "inbound_email",
                    false
            );
            reopenAfterReply(ticket, ReplyKind.REQUESTER, ticket.getRequesterEmail());
            return new ProcessResult(
                    Outcome.REPLIED_TO_EXISTING,
                    ticket.getId(),
                    reply.getId(),
                    pendingDownloads(message)
            );
        }

        if (ticketMatch.isPresent()) {
            log.info("[InboundEmailService] Inbound email matched ticket #{} but not its requester; opening a new ticket",
                    ticketMatch.get().getId());
        }

        if (isNoiseEmail(message)) {
            return new ProcessResult(Outcome.SKIPPED, null, null, List.of());
        }

        Ticket newTicket = ticketService.create(
                nonBlankOr(message.subject(), "(no subject)"),
                message.body(),
                // A bare "From: bob@example.com" has no display name; the requester needs one.
                nonBlankOr(message.fromName(), message.fromEmail()),
                message.fromEmail(),
                TicketPriority.MEDIUM,
                null
        );
        log.info("[InboundEmailService] Created ticket #{} from inbound email", newTicket.getId());

        return new ProcessResult(
                Outcome.CREATED_NEW,
                newTicket.getId(),
                null,
                pendingDownloads(message)
        );
    }

    /**
     * Whether the From address is the ticket's requester (compared
     * case-insensitively). Staff identity is never derived from From: an
     * agent writing to the ticket's own address is not the requester, so
     * the message becomes a new ticket instead. Agent replies by email go to
     * the agent's signed address and are handled by {@link #processAgentReply}.
     */
    static boolean isFromRequester(Ticket ticket, InboundMessage message) {
        String sender = Contact.normalizeEmail(message.fromEmail());
        if (sender.isEmpty()) {
            return false;
        }
        return sender.equals(Contact.normalizeEmail(ticket.getRequesterEmail()));
    }

    /**
     * Noise emails: empty body + empty subject, or from common
     * bounce/no-reply senders.
     */
    static boolean isNoiseEmail(InboundMessage message) {
        if ("no-reply@sns.amazonaws.com".equalsIgnoreCase(message.fromEmail())) {
            return true;
        }
        boolean bodyEmpty = message.body() == null || message.body().isBlank();
        boolean subjectEmpty = message.subject() == null || message.subject().isBlank();
        return bodyEmpty && subjectEmpty;
    }

    // ---- Agent reply by email ----------------------------------------------------------------------

    /**
     * Reserve old agent addresses even after the host turns off replies.
     */
    private String agentReplyAddress(InboundMessage message) {
        for (String address : message.recipientAddresses()) {
            if (MessageIdUtil.isAgentReplyTo(address)) {
                return address;
            }
        }
        return null;
    }

    /**
     * Post a staff member's emailed reply on the ticket, or reject it. An automatic reply (out of
     * office) is ignored first, with no notice.
     *
     * <p>Identity comes from the signed address alone. Each of these must hold, in this order, or
     * the message is rejected with the reason shown:
     * <pre>
     * 1. the address MAC verifies                     invalid_address (no notice)
     * 2. the agent profile it names exists            unknown_user (no notice)
     * 3. the ticket it names exists                   ticket_not_found
     * 4. From equals the profile's stored email       sender_mismatch
     * 5. the profile is an active agent or admin and
     *    may see the ticket (department and account
     *    scoping; reply.create, or
     *    reply.create_internal for a note, while
     *    roles and permissions are on)                no_access
     * 6. From's domain is allowed, when a list is set domain_not_allowed
     * 7. sender authentication passes, when required  not_authenticated, or
     *    (header results with no trusted
     *    authserv-id configured)                      authentication_not_configured
     * 8. text is left after cutting quoted history    empty_body
     * </pre>
     * A first line of exactly {@code #note} makes it an internal note.
     */
    private ProcessResult processAgentReply(InboundMessage message, String address) {
        if (message.isAutoReply()) {
            log.info("[InboundEmailService] Ignored an automatic reply to an agent address");
            return new ProcessResult(Outcome.IGNORED, null, null, List.of());
        }

        if (replySettings == null || !replySettings.agentRepliesActive()) {
            return rejectAgentReply(REJECT_INVALID_ADDRESS, null, null, null);
        }
        Optional<AgentReplyTarget> verified = MessageIdUtil.verifyAgentReplyTo(address, replySettings.inboundSecret());
        if (verified.isEmpty()) {
            return rejectAgentReply(REJECT_INVALID_ADDRESS, null, null, null);
        }
        long ticketId = verified.get().ticketId();

        AgentProfile agent = findAgent(verified.get().userId());
        if (agent == null) {
            return rejectAgentReply(REJECT_UNKNOWN_USER, null, null, ticketId);
        }

        Ticket ticket = tickets.findById(ticketId).orElse(null);
        if (ticket == null) {
            return rejectAgentReply(REJECT_TICKET_NOT_FOUND, agent, null, ticketId);
        }

        String storedEmail = Contact.normalizeEmail(agent.getEmail());
        if (storedEmail.isEmpty() || !storedEmail.equals(Contact.normalizeEmail(message.fromEmail()))) {
            return rejectAgentReply(REJECT_SENDER_MISMATCH, agent, ticket, ticketId);
        }

        AgentReplyBody body = agentReplyBody(message);

        if (!agentCanReply(agent, ticket, body.internalNote())) {
            return rejectAgentReply(REJECT_NO_ACCESS, agent, ticket, ticketId);
        }

        List<String> allowedDomains = replySettings.agentRepliesAllowedDomains();
        if (!allowedDomains.isEmpty() && !allowedDomains.contains(message.fromDomain())) {
            return rejectAgentReply(REJECT_DOMAIN_NOT_ALLOWED, agent, ticket, ticketId);
        }

        if (replySettings.agentRepliesRequireAuthentication()) {
            SenderAuthentication.Verdict verdict = SenderAuthentication.evaluate(
                    message.authentication(), message.fromDomain(), replySettings.trustedAuthservIds());
            if (verdict != SenderAuthentication.Verdict.PASS) {
                return rejectAgentReply(verdict == SenderAuthentication.Verdict.NOT_CONFIGURED
                        ? REJECT_AUTHENTICATION_NOT_CONFIGURED
                        : REJECT_NOT_AUTHENTICATED, agent, ticket, ticketId);
            }
        }

        if (QuotedReply.htmlToText(body.text()).isBlank()) {
            return rejectAgentReply(REJECT_EMPTY_BODY, agent, ticket, ticketId);
        }

        // Through TicketService, so the reply event fires and the customer is emailed exactly as
        // for a reply typed in the app. A note is internal and emails no customer.
        Reply reply = ticketService.addReply(ticket.getId(), body.text(), agent.getName(), agent.getEmail(), "agent",
                body.internalNote());

        if (!body.internalNote()) {
            reopenAfterReply(ticket, ReplyKind.AGENT, agent.getEmail());
        }

        log.info("[InboundEmailService] Agent email reply posted on ticket #{} (reply {}, internal note: {})",
                ticket.getId(), reply.getId(), body.internalNote());
        return new ProcessResult(Outcome.REPLIED_TO_EXISTING, ticket.getId(), reply.getId(), pendingDownloads(message),
                null, body.internalNote());
    }

    /** The agent profile an address names; its id is the profile's id. Null when there is none. */
    private AgentProfile findAgent(String userId) {
        long id;
        try {
            id = Long.parseLong(userId);
        } catch (NumberFormatException notAProfileId) {
            return null;
        }
        return agents.findById(id).orElse(null);
    }

    /**
     * Whether the profile passes the agent or admin gate and may reply on the ticket: department
     * visibility and account scoping apply, and while roles and permissions are on, the reply (or
     * note) permission.
     */
    private boolean agentCanReply(AgentProfile agent, Ticket ticket, boolean internalNote) {
        if (!agent.isActive() || !(agent.isAgent() || agent.isAdmin())) {
            return false;
        }
        TicketAccess scope = access == null ? null : access.getIfAvailable();
        if (scope != null && scope.enabled() && !scope.canReceiveStaff(ticket.getId(), agent.getId())) {
            return false;
        }
        AccessControl control = accessControl == null ? null : accessControl.getIfAvailable();
        if (control == null || !control.enforced()) {
            return true;
        }
        return control.allows(UsernamePasswordAuthenticationToken.authenticated(agent.getEmail(), null, List.of()),
                internalNote ? "reply.create_internal" : "reply.create");
    }

    /** The text to post and whether it is an internal note. */
    private record AgentReplyBody(String text, boolean internalNote) {
    }

    /**
     * The text to post for an agent's emailed reply, with quoted history cut, and whether it is an
     * internal note. Plain text is preferred.
     */
    private static AgentReplyBody agentReplyBody(InboundMessage message) {
        if (message.bodyText() != null && !message.bodyText().isEmpty()) {
            return extractNoteCommand(QuotedReply.stripText(message.bodyText(), false));
        }
        if (message.bodyHtml() != null && !message.bodyHtml().isEmpty()) {
            return extractNoteCommandFromHtml(QuotedReply.stripHtml(message.bodyHtml(), false));
        }
        return new AgentReplyBody("", false);
    }

    /** A first non-empty line of exactly {@code #note} (any case) is removed and marks a note. */
    static AgentReplyBody extractNoteCommand(String text) {
        List<String> lines = new ArrayList<>(List.of(LINE_BREAK.split(text, -1)));
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).isBlank()) {
                continue;
            }
            if (!lines.get(i).trim().equalsIgnoreCase(NOTE_COMMAND)) {
                return new AgentReplyBody(text, false);
            }
            lines.remove(i);
            return new AgentReplyBody(String.join("\n", lines).trim(), true);
        }
        return new AgentReplyBody(text, false);
    }

    private static AgentReplyBody extractNoteCommandFromHtml(String html) {
        String plain = QuotedReply.htmlToText(HTML_LINE_BREAK.matcher(html).replaceAll("\n"));
        if (!extractNoteCommand(plain).internalNote()) {
            return new AgentReplyBody(html, false);
        }
        Matcher m = HTML_NOTE_COMMAND.matcher(html);
        return new AgentReplyBody(m.find() ? html.substring(0, m.start()) + html.substring(m.end()) : html, true);
    }

    /**
     * Log an agent's emailed reply as rejected, and tell the staff member at their stored address
     * (at most three notices an hour), unless the reason is one that sends no notice or notices
     * are turned off.
     */
    private ProcessResult rejectAgentReply(String reason, AgentProfile agent, Ticket ticket, Long ticketId) {
        log.warn("[InboundEmailService] Agent email reply rejected: {} (ticket #{}, agent {})", reason,
                ticket != null ? ticket.getId() : ticketId, agent == null ? null : agent.getId());
        ProcessResult result = new ProcessResult(Outcome.REJECTED, ticket == null ? null : ticket.getId(), null,
                List.of(), reason, false);

        if (agent == null || SILENT_REJECTIONS.contains(reason) || !replySettings.agentRepliesNotifyOnRejection()) {
            return result;
        }
        String storedEmail = agent.getEmail() == null ? "" : agent.getEmail().trim();
        EmailService mailer = email == null ? null : email.getIfAvailable();
        if (storedEmail.isEmpty() || mailer == null) {
            return result;
        }

        // A loop of rejections (a misconfigured forwarder, say) sends at most a few notices an
        // hour per person.
        if (noticeLimiter != null && !noticeLimiter.tryAcquire("agent:" + agent.getId())) {
            log.info("[InboundEmailService] Agent email reply rejection notice rate-limited (agent {})", agent.getId());
            return result;
        }

        String reference = ticket != null && ticket.getTicketNumber() != null
                ? ticket.getTicketNumber()
                : "#" + (ticketId == null ? "?" : ticketId);
        String url = ticket != null && !REJECT_NO_ACCESS.equals(reason) ? agentTicketUrl(ticket) : null;
        mailer.sendAgentReplyRejected(storedEmail, agent.getName(), reference, reason, url);
        return result;
    }

    /** The ticket's agent page, or null without {@code escalated.email.app-url} or the UI. */
    private String agentTicketUrl(Ticket ticket) {
        String base = properties == null ? null : properties.getEmail().getAppUrl();
        UiRoutes table = routes == null ? null : routes.getIfAvailable();
        if (base == null || base.isBlank() || table == null || ticket.getTicketNumber() == null) {
            return null;
        }
        try {
            return base.trim().replaceAll("/+$", "") + table.url("escalated.agent.tickets.show", ticket.getTicketNumber());
        } catch (IllegalArgumentException noSuchRoute) {
            return null;
        }
    }

    /**
     * Reopen a resolved or closed ticket after an emailed reply, as
     * {@code reopen_on_requester_reply} / {@code reopen_on_agent_reply} say: always (resolved or
     * closed), resolved_only, or never. Without settings, as before: always for a requester.
     */
    private void reopenAfterReply(Ticket ticket, ReplyKind kind, String actorEmail) {
        String mode = replySettings != null ? replySettings.reopenOnReply(kind)
                : (kind == ReplyKind.REQUESTER ? InboundEmailSettings.REOPEN_ALWAYS : InboundEmailSettings.REOPEN_NEVER);
        boolean reopen = switch (mode) {
            case InboundEmailSettings.REOPEN_ALWAYS ->
                    ticket.getStatus() == TicketStatus.RESOLVED || ticket.getStatus() == TicketStatus.CLOSED;
            case InboundEmailSettings.REOPEN_RESOLVED_ONLY -> ticket.getStatus() == TicketStatus.RESOLVED;
            default -> false;
        };
        if (reopen) {
            ticketService.changeStatus(ticket.getId(), TicketStatus.REOPENED, actorEmail);
        }
    }

    /**
     * A requester's emailed reply, with quoted history cut when {@code strip_quoted_requester_replies}
     * is on (kept whole if nothing is left above the cut). Off by default: the body is saved as it
     * came.
     */
    private String requesterReplyBody(InboundMessage message) {
        if (replySettings == null || !replySettings.stripQuotedRequesterReplies()) {
            return message.body();
        }
        if (message.bodyText() != null && !message.bodyText().isEmpty()) {
            return QuotedReply.stripText(message.bodyText());
        }
        if (message.bodyHtml() != null) {
            return QuotedReply.stripHtml(message.bodyHtml());
        }
        return message.body();
    }

    private static String nonBlankOr(String value, String fallback) {
        return (value == null || value.isBlank()) ? fallback : value;
    }

    private static List<PendingAttachment> pendingDownloads(InboundMessage message) {
        List<PendingAttachment> list = new ArrayList<>();
        if (message.attachments() == null) {
            return list;
        }
        for (InboundAttachment a : message.attachments()) {
            if (a.downloadUrl() != null && a.content() == null) {
                list.add(new PendingAttachment(
                        a.name(),
                        a.contentType(),
                        a.sizeBytes(),
                        a.downloadUrl()
                ));
            }
        }
        return list;
    }

    public enum Outcome {
        REPLIED_TO_EXISTING,
        CREATED_NEW,
        SKIPPED,
        /** An agent's emailed reply that failed a check; see {@link ProcessResult#reason()}. */
        REJECTED,
        /** An automatic reply (out of office) to an agent address: not acted on. */
        IGNORED
    }

    /**
     * What processing did.
     *
     * @param reason for {@link Outcome#REJECTED}: the reason code ({@code REJECT_*}), else null
     * @param internalNote an agent's emailed reply that started with {@code #note} and was saved
     *     as an internal note
     * @param replayed a redelivery of a message already handled: the earlier result, with nothing
     *     done again
     */
    public record ProcessResult(
            Outcome outcome,
            Long ticketId,
            Long replyId,
            List<PendingAttachment> pendingAttachmentDownloads,
            String reason,
            boolean internalNote,
            boolean replayed
    ) {

        public ProcessResult(Outcome outcome, Long ticketId, Long replyId,
                             List<PendingAttachment> pendingAttachmentDownloads, String reason,
                             boolean internalNote) {
            this(outcome, ticketId, replyId, pendingAttachmentDownloads, reason, internalNote, false);
        }

        public ProcessResult(Outcome outcome, Long ticketId, Long replyId,
                             List<PendingAttachment> pendingAttachmentDownloads) {
            this(outcome, ticketId, replyId, pendingAttachmentDownloads, null, false);
        }
    }

    public record PendingAttachment(
            String name,
            String contentType,
            Long sizeBytes,
            String downloadUrl
    ) {
    }
}
