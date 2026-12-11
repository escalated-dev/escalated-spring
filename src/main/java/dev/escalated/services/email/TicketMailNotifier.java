package dev.escalated.services.email;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketFollower;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.TicketFollowerRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.security.TicketAccess;
import dev.escalated.services.AgentPanelService;
import dev.escalated.services.EmailService;
import dev.escalated.services.email.TicketMail.Content;
import dev.escalated.services.email.TicketMail.Kind;
import dev.escalated.services.email.TicketMail.Threading;
import dev.escalated.services.email.TicketMailContent.Audience;
import dev.escalated.ui.UiRoutes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Ticket notification email, as escalated-laravel's {@code SendNewTicketNotifications},
 * {@code SendReplyNotifications}, {@code SendAssignmentNotification} and
 * {@code SendStatusChangeNotification}, with Laravel's recipients:
 *
 * <ul>
 *   <li>New ticket: the requester, and the assignee when the ticket starts assigned.</li>
 *   <li>Public reply: an agent's or the system's reply goes to the requester; the assignee and
 *       the followers get every reply they did not write. Internal notes are never emailed.</li>
 *   <li>Assigned: the new assignee, unless they assigned it to themselves.</li>
 *   <li>Status changed (resolved included): the requester and the followers.</li>
 * </ul>
 *
 * <p>Mail to the requester needs {@code notify_requesters_by_email}, mail to agents needs
 * {@code notify_agents_by_email} (see {@link TicketMailSettings}); both are off by default.
 * Nobody is emailed about their own action, an agent only about a ticket they may see, and live
 * chat tickets not while the chat is live. Each recipient gets a message of their own.
 *
 * <p>{@link TicketMailListener} calls {@link #dispatch} after the change has committed; it runs
 * on another thread, so a slow mail server never holds a request open.
 */
@Component
public class TicketMailNotifier {

    private static final Logger log = LoggerFactory.getLogger(TicketMailNotifier.class);

    /** What happened, captured when the event was raised. */
    public record Job(
            Kind kind,
            Long ticketId,
            Long replyId,
            Long agentId,
            String actorEmail,
            String oldStatus,
            String newStatus) {

        public static Job newTicket(Long ticketId, Long startingAssigneeId, String actorEmail) {
            return new Job(Kind.NEW_TICKET, ticketId, null, startingAssigneeId, actorEmail, null, null);
        }

        public static Job reply(Long ticketId, Long replyId) {
            return new Job(Kind.TICKET_REPLY, ticketId, replyId, null, null, null, null);
        }

        public static Job assigned(Long ticketId, Long agentId, String actorEmail) {
            return new Job(Kind.TICKET_ASSIGNED, ticketId, null, agentId, actorEmail, null, null);
        }

        public static Job statusChanged(Long ticketId, String oldStatus, String newStatus, String actorEmail) {
            return new Job(Kind.STATUS_CHANGED, ticketId, null, null, actorEmail, oldStatus, newStatus);
        }
    }

    private final TicketMailSettings settings;
    private final EmailService email;
    private final TicketRepository tickets;
    private final ReplyRepository replies;
    private final AgentProfileRepository agents;
    private final TicketFollowerRepository followers;
    private final EscalatedProperties properties;
    private final ObjectProvider<UiRoutes> routes;
    private final ObjectProvider<TicketAccess> access;
    private final ObjectProvider<PlatformTransactionManager> transactions;

    public TicketMailNotifier(
            TicketMailSettings settings,
            EmailService email,
            TicketRepository tickets,
            ReplyRepository replies,
            AgentProfileRepository agents,
            TicketFollowerRepository followers,
            EscalatedProperties properties,
            ObjectProvider<UiRoutes> routes,
            ObjectProvider<TicketAccess> access,
            @Qualifier(EscalatedTransactionManagers.ESCALATED) ObjectProvider<PlatformTransactionManager> transactions) {
        this.settings = settings;
        this.email = email;
        this.tickets = tickets;
        this.replies = replies;
        this.agents = agents;
        this.followers = followers;
        this.properties = properties;
        this.routes = routes;
        this.access = access;
        this.transactions = transactions;
    }

    /** Works out and sends the emails for {@code job}, on another thread. Never throws. */
    @Async
    public void dispatch(Job job) {
        try {
            deliver(prepare(job));
        } catch (RuntimeException failed) {
            log.warn("Escalated could not send ticket email ({} on ticket {}): {}", job.kind(), job.ticketId(),
                    failed.getMessage());
        }
    }

    /** Sends each email on its own; a failure is logged and the rest are still sent. */
    public int deliver(List<TicketMail> mails) {
        int sent = 0;
        for (TicketMail mail : mails) {
            if (email.sendTicketNotification(mail)) {
                sent++;
            }
        }
        return sent;
    }

    /** The emails {@code job} calls for, one per recipient. Empty when both switches are off. */
    public List<TicketMail> prepare(Job job) {
        if (job == null || job.ticketId() == null) {
            return List.of();
        }
        boolean toRequesters = settings.notifyRequesters();
        boolean toAgents = settings.notifyAgents();
        if (!toRequesters && !toAgents) {
            return List.of();
        }
        if (job.kind() == Kind.TICKET_ASSIGNED && !toAgents) {
            return List.of();
        }
        return readOnly(() -> {
            Ticket ticket = tickets.findById(job.ticketId()).orElse(null);
            if (ticket == null || ticket.getStatus() == TicketStatus.LIVE) {
                return List.of();
            }
            return switch (job.kind()) {
                case NEW_TICKET -> newTicket(ticket, job, toRequesters, toAgents);
                case TICKET_REPLY -> reply(ticket, job, toRequesters, toAgents);
                case TICKET_ASSIGNED -> assigned(ticket, job);
                case STATUS_CHANGED -> statusChanged(ticket, job, toRequesters, toAgents);
            };
        });
    }

    // ---- The four notifications ----------------------------------------------------------------

    private List<TicketMail> newTicket(Ticket ticket, Job job, boolean toRequesters, boolean toAgents) {
        Recipients list = new Recipients();
        MailRecipient requester = requester(ticket);
        if (toRequesters) {
            list.add(requester);
        }
        if (toAgents && job.agentId() != null) {
            MailRecipient assignee = staff(job.agentId(), ticket);
            if (assignee != null && !(requester != null && same(assignee.email(), requester.email()))) {
                list.add(assignee);
            }
        }
        List<TicketMail> mails = new ArrayList<>();
        for (MailRecipient to : list.all()) {
            Audience audience = audience(to);
            mails.add(mail(Kind.NEW_TICKET, ticket, to,
                    TicketMailContent.newTicketSubject(ticket.getTicketNumber(), ticket.getSubject()),
                    TicketMailContent.newTicket(ticket.getTicketNumber(), ticket.getSubject(), priority(ticket),
                            ticket.getBody(), audience, url(ticket, audience)),
                    Threading.root()));
        }
        return mails;
    }

    private List<TicketMail> reply(Ticket ticket, Job job, boolean toRequesters, boolean toAgents) {
        Reply reply = job.replyId() == null ? null : replies.findById(job.replyId()).orElse(null);
        if (reply == null || reply.isInternal()) {
            return List.of();
        }
        boolean fromCustomer = AgentPanelService.customerSide(reply);
        String author = reply.getAuthorEmail();
        MailRecipient requester = requester(ticket);
        AgentProfile assignee = ticket.getAssignedAgent();

        Recipients list = new Recipients();
        if (toRequesters && !fromCustomer && requester != null && !same(author, requester.email())) {
            list.add(requester);
        }
        if (toAgents) {
            if (assignee != null && !same(author, assignee.getEmail())) {
                list.add(staff(assignee.getId(), ticket));
            }
            for (MailRecipient follower : followers(ticket)) {
                if (!same(author, follower.email())
                        && !(requester != null && same(follower.email(), requester.email()))
                        && !(assignee != null && assignee.getId().equals(follower.agentId()))) {
                    list.add(follower);
                }
            }
        }

        boolean system = "system".equalsIgnoreCase(reply.getAuthorType());
        List<TicketMail> mails = new ArrayList<>();
        for (MailRecipient to : list.all()) {
            Audience audience = audience(to);
            mails.add(mail(Kind.TICKET_REPLY, ticket, to,
                    TicketMailContent.replySubject(ticket.getTicketNumber(), ticket.getSubject()),
                    TicketMailContent.reply(ticket.getTicketNumber(), ticket.getSubject(), reply.getBody(), audience,
                            fromCustomer, url(ticket, audience)),
                    Threading.reply(reply.getId(), system)));
        }
        return mails;
    }

    private List<TicketMail> assigned(Ticket ticket, Job job) {
        MailRecipient assignee = staff(job.agentId(), ticket);
        // Assigning a ticket to yourself tells you nothing.
        if (assignee == null || same(job.actorEmail(), assignee.email())) {
            return List.of();
        }
        return List.of(mail(Kind.TICKET_ASSIGNED, ticket, assignee,
                TicketMailContent.assignedSubject(ticket.getTicketNumber()),
                TicketMailContent.assigned(ticket.getTicketNumber(), ticket.getSubject(), priority(ticket),
                        ticket.getBody(), url(ticket, Audience.AGENT)),
                Threading.follow()));
    }

    private List<TicketMail> statusChanged(Ticket ticket, Job job, boolean toRequesters, boolean toAgents) {
        if (job.oldStatus() == null || job.newStatus() == null || job.oldStatus().equalsIgnoreCase(job.newStatus())) {
            return List.of();
        }
        String actor = job.actorEmail();
        MailRecipient requester = requester(ticket);
        Recipients list = new Recipients();
        if (toRequesters && requester != null && !same(actor, requester.email())) {
            list.add(requester);
        }
        if (toAgents) {
            for (MailRecipient follower : followers(ticket)) {
                if (!same(actor, follower.email()) && !(requester != null && same(follower.email(), requester.email()))) {
                    list.add(follower);
                }
            }
        }
        List<TicketMail> mails = new ArrayList<>();
        for (MailRecipient to : list.all()) {
            Audience audience = audience(to);
            mails.add(mail(Kind.STATUS_CHANGED, ticket, to,
                    TicketMailContent.statusSubject(ticket.getTicketNumber(), job.newStatus()),
                    TicketMailContent.statusChanged(ticket.getTicketNumber(), ticket.getSubject(), job.oldStatus(),
                            job.newStatus(), audience, url(ticket, audience)),
                    Threading.follow()));
        }
        return mails;
    }

    // ---- Recipients ------------------------------------------------------------------------------

    /** The requester, by the ticket's requester email (a guest's email on a guest ticket). */
    private static MailRecipient requester(Ticket ticket) {
        String address = ticket.getRequesterEmail();
        if (address == null || address.isBlank()) {
            return null;
        }
        return MailRecipient.requester(address.trim(), ticket.getRequesterName());
    }

    /** An active agent or admin with an address, who may see the ticket. */
    private MailRecipient staff(Long agentId, Ticket ticket) {
        if (agentId == null) {
            return null;
        }
        AgentProfile agent = agents.findById(agentId).orElse(null);
        if (agent == null || !agent.isActive() || !(agent.isAgent() || agent.isAdmin())
                || agent.getEmail() == null || agent.getEmail().isBlank()) {
            return null;
        }
        TicketAccess scope = access.getIfAvailable();
        if (scope != null && scope.enabled() && !scope.canReceiveStaff(ticket.getId(), agentId)) {
            return null;
        }
        return MailRecipient.staff(agent.getEmail().trim(), agent.getName(), agent.getId())
                .requesterIf(ticket.getRequesterEmail());
    }

    /** The ticket's followers who are staff. A follower's user id is their agent profile id. */
    private List<MailRecipient> followers(Ticket ticket) {
        List<MailRecipient> out = new ArrayList<>();
        for (TicketFollower follower : followers.findByTicketId(ticket.getId())) {
            Long agentId;
            try {
                agentId = Long.valueOf(follower.getUserId().trim());
            } catch (NumberFormatException | NullPointerException notAnAgent) {
                continue;
            }
            MailRecipient recipient = staff(agentId, ticket);
            if (recipient != null) {
                out.add(recipient);
            }
        }
        return out;
    }

    private static Audience audience(MailRecipient to) {
        return to.agent() ? Audience.AGENT : Audience.REQUESTER;
    }

    /** One entry per address and per agent, in the order added. */
    private static final class Recipients {
        private final List<MailRecipient> entries = new ArrayList<>();
        private final Set<String> emails = new HashSet<>();
        private final Set<Long> agentIds = new HashSet<>();

        void add(MailRecipient recipient) {
            if (recipient == null || recipient.email() == null || recipient.email().isBlank()) {
                return;
            }
            String key = recipient.email().trim().toLowerCase(Locale.ROOT);
            if (emails.contains(key) || (recipient.agentId() != null && agentIds.contains(recipient.agentId()))) {
                return;
            }
            emails.add(key);
            if (recipient.agentId() != null) {
                agentIds.add(recipient.agentId());
            }
            entries.add(recipient);
        }

        List<MailRecipient> all() {
            return entries;
        }
    }

    // ---- Building --------------------------------------------------------------------------------

    private static TicketMail mail(Kind kind, Ticket ticket, MailRecipient to, String subject, Content content,
                                   Threading threading) {
        return new TicketMail(kind, ticket.getId(), ticket.getTicketNumber(), to, subject, content, threading);
    }

    private static String priority(Ticket ticket) {
        return ticket.getPriority() == null ? null : ticket.getPriority().name();
    }

    /**
     * The ticket's page for this reader: the agent ticket page for staff, the customer ticket page
     * for the requester. Null without {@code escalated.email.app-url} or without the UI.
     */
    private String url(Ticket ticket, Audience audience) {
        String base = properties.getEmail().getAppUrl();
        UiRoutes table = routes.getIfAvailable();
        if (base == null || base.isBlank() || table == null || ticket.getTicketNumber() == null) {
            return null;
        }
        String root = base.trim().replaceAll("/+$", "");
        String name = audience == Audience.AGENT ? "escalated.agent.tickets.show" : "escalated.customer.tickets.show";
        try {
            return root + table.url(name, ticket.getTicketNumber());
        } catch (IllegalArgumentException noSuchRoute) {
            return null;
        }
    }

    private static boolean same(String a, String b) {
        return a != null && b != null && !a.isBlank() && a.trim().equalsIgnoreCase(b.trim());
    }

    private <T> T readOnly(Supplier<T> work) {
        TicketAccess scope = access.getIfAvailable();
        Supplier<T> unrestricted = scope == null ? work : () -> scope.withoutRestriction(work);
        PlatformTransactionManager manager = transactions.getIfAvailable();
        if (manager == null) {
            return unrestricted.get();
        }
        TransactionTemplate template = new TransactionTemplate(manager);
        template.setReadOnly(true);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> unrestricted.get());
    }
}
