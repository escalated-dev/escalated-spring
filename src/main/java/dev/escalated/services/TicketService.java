package dev.escalated.services;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.dto.CustomerTicketDto;
import dev.escalated.dto.CustomerTicketSummaryDto;
import dev.escalated.dto.GuestReplyDto;
import dev.escalated.dto.GuestTicketDto;
import dev.escalated.dto.TicketDetailDto;
import dev.escalated.events.ReplyEvent;
import dev.escalated.events.TicketEvent;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.ChatSession;
import dev.escalated.models.Contact;
import dev.escalated.models.CustomTicketStatus;
import dev.escalated.models.Reply;
import dev.escalated.models.Tag;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketActivity;
import dev.escalated.models.TicketLink;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ChatSessionRepository;
import dev.escalated.repositories.ContactRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.TagRepository;
import dev.escalated.repositories.TicketActivityRepository;
import dev.escalated.repositories.TicketLinkRepository;
import dev.escalated.repositories.TicketRepository;

import jakarta.persistence.EntityNotFoundException;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class TicketService {
    @org.springframework.beans.factory.annotation.Autowired
    private dev.escalated.security.TicketAccess access;

    @org.springframework.beans.factory.annotation.Autowired private TicketAccounts accounts;
    @org.springframework.beans.factory.annotation.Autowired private TicketSearch search;
    @org.springframework.beans.factory.annotation.Autowired(required = false) private TicketStatuses statuses;

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> search(
            String query,
            Long agentId,
            TicketStatus status,
            Long departmentId,
            String ticketType,
            String accountType,
            String accountId,
            Pageable pageable) {
        return search.find(
                query, agentId, status, departmentId, ticketType, accountType, accountId, pageable);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private dev.escalated.repositories.DepartmentRepository departments;

    private final TicketRepository ticketRepository;
    private final ReplyRepository replyRepository;
    private final TagRepository tagRepository;
    private final TicketActivityRepository activityRepository;
    private final AgentProfileRepository agentRepository;
    private final ChatSessionRepository chatSessionRepository;
    private final TicketLinkRepository ticketLinkRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final SlaService slaService;
    private final AuditLogService auditLogService;
    private final ContactRepository contactRepository;
    private final TicketSubjectService ticketSubjectService;

    public TicketService(TicketRepository ticketRepository,
                         ReplyRepository replyRepository,
                         TagRepository tagRepository,
                         TicketActivityRepository activityRepository,
                         AgentProfileRepository agentRepository,
                         ChatSessionRepository chatSessionRepository,
                         TicketLinkRepository ticketLinkRepository,
                         ApplicationEventPublisher eventPublisher,
                         SlaService slaService,
                         AuditLogService auditLogService,
                         ContactRepository contactRepository,
                         TicketSubjectService ticketSubjectService) {
        this.ticketRepository = ticketRepository;
        this.replyRepository = replyRepository;
        this.tagRepository = tagRepository;
        this.activityRepository = activityRepository;
        this.agentRepository = agentRepository;
        this.chatSessionRepository = chatSessionRepository;
        this.ticketLinkRepository = ticketLinkRepository;
        this.eventPublisher = eventPublisher;
        this.slaService = slaService;
        this.auditLogService = auditLogService;
        this.contactRepository = contactRepository;
        this.ticketSubjectService = ticketSubjectService;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Ticket findById(Long id) {
        return ticketRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Ticket not found: " + id));
    }

    /**
     * Returns a detail DTO for a single ticket, including chat session fields,
     * requester ticket count, and related tickets. Used by show endpoints only.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public TicketDetailDto findByIdWithDetail(Long id) {
        Ticket ticket = findById(id);

        // Chat session fields (null when the ticket is not a live-chat)
        Long chatSessionId = null;
        Instant chatStartedAt = null;
        List<Reply> chatMessages = null;
        Map<String, Object> chatMetadata = null;

        if ("chat".equals(ticket.getChannel())) {
            ChatSession session = chatSessionRepository.findByTicketId(ticket.getId()).orElse(null);
            if (session != null) {
                chatSessionId = session.getId();
                chatStartedAt = session.getCreatedAt();
                chatMessages = replyRepository.findByTicketIdOrderByCreatedAtAsc(ticket.getId());

                chatMetadata = new LinkedHashMap<>();
                chatMetadata.put("visitor_name", session.getVisitorName());
                chatMetadata.put("visitor_email", session.getVisitorEmail());
                chatMetadata.put("status", session.getStatus());
                chatMetadata.put("accepted_at", session.getAcceptedAt());
                chatMetadata.put("ended_at", session.getEndedAt());
                chatMetadata.put("last_activity_at", session.getLastActivityAt());
            }
        }

        // Requester context
        long requesterTicketCount = ticketRepository.countByRequesterEmail(ticket.getRequesterEmail());

        // Related / linked tickets
        List<TicketLink> links = ticketLinkRepository.findByTicketId(ticket.getId());
        List<TicketDetailDto.RelatedTicketDto> relatedTickets = new ArrayList<>();
        for (TicketLink link : links) {
            Ticket other = link.getSourceTicket().getId().equals(ticket.getId())
                    ? link.getTargetTicket()
                    : link.getSourceTicket();
            relatedTickets.add(new TicketDetailDto.RelatedTicketDto(
                    other.getId(),
                    other.getTicketNumber(),
                    other.getSubject(),
                    other.getStatus().name(),
                    link.getLinkType()));
        }

        TicketDetailDto detail = new TicketDetailDto(ticket, chatSessionId, chatStartedAt,
                chatMessages, chatMetadata, requesterTicketCount, relatedTickets);
        detail.setSubjects(ticketSubjectService.serializeForTicket(ticket));
        return detail;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Ticket findByTicketNumber(String ticketNumber) {
        return ticketRepository
                .findByTicketNumber(ticketNumber)
                .orElseThrow(
                        () -> new EntityNotFoundException("Ticket not found: " + ticketNumber));
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> findAll(Pageable pageable) {
        return ticketRepository.findAll(pageable);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> findByStatus(TicketStatus status, Pageable pageable) {
        return ticketRepository.findByStatus(status, pageable);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> findByAssignedAgent(Long agentId, Pageable pageable) {
        return ticketRepository.findByAssignedAgentId(agentId, pageable);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> findByRequesterEmail(String email, Pageable pageable) {
        return ticketRepository.findByRequesterEmail(email, pageable);
    }

    /** The tickets a customer (identified by email, any case) requested. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<Ticket> findRequestedBy(String email, Pageable pageable) {
        return ticketRepository.findByRequesterEmailIgnoreCase(email, pageable);
    }

    /** The customer's own tickets as they see them in their list (see {@link CustomerTicketSummaryDto}). */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Page<CustomerTicketSummaryDto> findCustomerTickets(String email, Pageable pageable) {
        return findRequestedBy(email, pageable).map(CustomerTicketSummaryDto::from);
    }

    /**
     * A ticket the customer with this email requested.
     *
     * @throws EntityNotFoundException when there is no such ticket or it is
     *     someone else's, so the two cannot be told apart
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Ticket findRequestedBy(Long id, String email) {
        Ticket ticket = ticketRepository.findById(id).orElse(null);
        if (ticket == null || email == null || ticket.getRequesterEmail() == null
                || !ticket.getRequesterEmail().equalsIgnoreCase(email.trim())) {
            throw new EntityNotFoundException("Ticket not found: " + id);
        }
        return ticket;
    }

    /**
     * The customer's own ticket as they see it: public replies only, no staff
     * detail (see {@link CustomerTicketDto}).
     *
     * @throws EntityNotFoundException when there is no such ticket or it is
     *     someone else's
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public CustomerTicketDto findCustomerView(Long id, String email) {
        return CustomerTicketDto.from(findRequestedBy(id, email));
    }

    /**
     * The public replies on the customer's own ticket, as they see them: no
     * internal notes, no author emails.
     *
     * @throws EntityNotFoundException when there is no such ticket or it is
     *     someone else's
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<GuestReplyDto> findCustomerReplies(Long id, String email) {
        Ticket ticket = findRequestedBy(id, email);
        return getPublicReplies(ticket.getId()).stream()
                .map(GuestReplyDto::from)
                .toList();
    }

    /** A ticket's replies without internal notes, oldest first. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<Reply> getPublicReplies(Long ticketId) {
        return replyRepository.findByTicketIdAndInternalFalseOrderByCreatedAtAsc(ticketId);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket create(String subject, String body, String requesterName, String requesterEmail,
                         TicketPriority priority, Long departmentId) {
        return create(subject, body, requesterName, requesterEmail, priority, departmentId, null);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket create(
            String subject,
            String body,
            String requesterName,
            String requesterEmail,
            TicketPriority priority,
            Long departmentId,
            String ticketType) {
        return create(subject, body, requesterName, requesterEmail, priority, departmentId, ticketType, null);
    }

    /**
     * Create a ticket carrying host metadata (see {@code WidgetMetadata}),
     * stored with the ticket in the same insert.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket create(
            String subject,
            String body,
            String requesterName,
            String requesterEmail,
            TicketPriority priority,
            Long departmentId,
            String ticketType,
            java.util.Map<String, Object> metadata) {
        return create(subject, body, requesterName, requesterEmail, priority, departmentId, ticketType, metadata,
                null);
    }

    /**
     * As above, filed on {@code channel} ({@code null} keeps the default,
     * {@code email}); the ticket-created event already carries it.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket create(
            String subject,
            String body,
            String requesterName,
            String requesterEmail,
            TicketPriority priority,
            Long departmentId,
            String ticketType,
            java.util.Map<String, Object> metadata,
            String channel) {
        Ticket ticket = new Ticket();
        if (channel != null) {
            ticket.setChannel(channel);
        }
        ticket.setMetadata(metadata);
        ticket.setSubject(subject);
        ticket.setBody(body);
        ticket.setRequesterName(requesterName);
        ticket.setRequesterEmail(requesterEmail);
        ticket.setPriority(priority != null ? priority : TicketPriority.MEDIUM);
        ticket.setTicketNumber(generateTicketNumber());
        ticket.setGuestAccessToken(UUID.randomUUID().toString());

        // Dedupe repeat guests by email (Pattern B).
        Contact contact = findOrCreateContact(requesterEmail, requesterName);
        if (contact != null) {
            ticket.setContact(contact);
        }

        if (departmentId != null) {
            ticket.setDepartment(new dev.escalated.models.Department());
            ticket.getDepartment().setId(departmentId);
        }

        ticket.setTicketType(ticketType);
        if (accounts != null) {
            accounts.fromRequester(ticket);
        }
        slaService.applySlaPolicy(ticket);

        Ticket saved = ticketRepository.save(ticket);

        logActivity(saved, "created", "Ticket created", requesterEmail, null, null);
        auditLogService.log("create", "Ticket", saved.getId(), requesterEmail, null, null);
        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.CREATED, requesterEmail));

        return saved;
    }

    /**
     * Resolve or create a Contact by email (trim + lowercase). Uses the
     * Pattern B pure statics {@link Contact#normalizeEmail} and
     * {@link Contact#decideAction} for branch selection. Matches the
     * reference impl shipped across the other framework PRs.
     *
     * @return the resolved Contact, or null if email is blank/unreadable.
     */
    private Contact findOrCreateContact(String email, String name) {
        String normalized = Contact.normalizeEmail(email);
        if (normalized.isEmpty()) {
            return null;
        }
        Contact existing = contactRepository.findByEmail(normalized).orElse(null);
        Contact.Action action = Contact.decideAction(existing, name);
        switch (action) {
            case RETURN_EXISTING:
                return existing;
            case UPDATE_NAME:
                existing.setName(name);
                return contactRepository.save(existing);
            case CREATE:
            default:
                Contact created = new Contact();
                created.setEmail(normalized);
                created.setName(name);
                return contactRepository.save(created);
        }
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket update(Long id, String subject, String body, TicketPriority priority) {
        return update(id, subject, body, priority, null, null);
    }

    /**
     * As above, also setting the ticket type and replacing the host metadata. A null argument
     * leaves that field as it is. One {@code ticket.updated} either way.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket update(Long id, String subject, String body, TicketPriority priority, String ticketType,
                         java.util.Map<String, Object> metadata) {
        Ticket ticket = findById(id);
        if (subject != null) {
            ticket.setSubject(subject);
        }
        if (body != null) {
            ticket.setBody(body);
        }
        if (ticketType != null) {
            ticket.setTicketType(ticketType);
        }
        if (metadata != null) {
            ticket.setMetadata(metadata);
        }
        if (priority != null && priority != ticket.getPriority()) {
            String oldPriority = ticket.getPriority().name();
            ticket.setPriority(priority);
            logActivity(
                    ticket,
                    "priority_changed",
                    "Priority changed",
                    null,
                    oldPriority,
                    priority.name());
            eventPublisher.publishEvent(
                    new TicketEvent(this, ticket, TicketEvent.Type.PRIORITY_CHANGED, null, oldPriority, priority.name()));
        }

        Ticket saved = ticketRepository.save(ticket);
        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.UPDATED, null));
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket changeStatus(Long id, TicketStatus newStatus, String actorEmail) {
        return transition(findById(id), newStatus, null, actorEmail);
    }

    /**
     * Gives the ticket a custom status: its category's built-in anchor becomes the status, through
     * the same path as a built-in change, so resolving stamps {@code resolved_at}, stops the SLA and
     * raises {@code ticket.resolved} as a built-in resolve does.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket changeCustomStatus(Long id, CustomTicketStatus customStatus, String actorEmail) {
        return transition(
                findById(id), TicketStatuses.anchorOf(customStatus.getCategory()), customStatus, actorEmail);
    }

    /**
     * A status as an input names it: a built-in value (see {@link TicketStatuses#builtIn}) or a
     * custom status slug. Anything else is an {@link IllegalArgumentException}, as before.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket changeStatusByName(Long id, String status, String actorEmail) {
        TicketStatus builtIn = TicketStatuses.builtIn(status);
        if (builtIn != null) {
            return changeStatus(id, builtIn, actorEmail);
        }
        CustomTicketStatus custom = statuses == null ? null : statuses.custom(status).orElse(null);
        if (custom == null) {
            throw new IllegalArgumentException("Unknown ticket status: " + status);
        }
        return changeCustomStatus(id, custom, actorEmail);
    }

    private Ticket transition(Ticket ticket, TicketStatus newStatus, CustomTicketStatus newCustom, String actorEmail) {
        TicketStatus oldStatus = ticket.getStatus();
        CustomTicketStatus oldCustom = ticket.getCustomStatus();
        boolean sameCustom = oldCustom == null ? newCustom == null
                : newCustom != null && java.util.Objects.equals(oldCustom.getId(), newCustom.getId());

        if (oldStatus == newStatus && sameCustom) {
            return ticket;
        }

        if (newCustom == null) {
            ticket.setStatus(newStatus);
        } else {
            ticket.setCustomStatus(newCustom, newStatus);
        }

        if (oldStatus != newStatus) {
            if (newStatus == TicketStatus.RESOLVED) {
                ticket.setResolvedAt(Instant.now());
            } else if (newStatus == TicketStatus.CLOSED) {
                ticket.setClosedAt(Instant.now());
            } else if (newStatus == TicketStatus.REOPENED) {
                // As escalated-laravel's Ticket::markReopened.
                ticket.setResolvedAt(null);
                ticket.setClosedAt(null);
            }
        }

        logActivity(
                ticket,
                "status_changed",
                "Status changed",
                actorEmail,
                oldCustom != null ? oldCustom.getSlug() : oldStatus.name(),
                newCustom != null ? newCustom.getSlug() : newStatus.name());
        Ticket saved = ticketRepository.save(ticket);

        // A move between sub-statuses of one built-in status is a status change and nothing more.
        TicketEvent.Type eventType = oldStatus == newStatus ? TicketEvent.Type.STATUS_CHANGED : switch (newStatus) {
            case CLOSED -> TicketEvent.Type.CLOSED;
            case RESOLVED -> TicketEvent.Type.RESOLVED;
            case OPEN, REOPENED -> oldStatus == TicketStatus.CLOSED || oldStatus == TicketStatus.RESOLVED
                    ? TicketEvent.Type.REOPENED : TicketEvent.Type.STATUS_CHANGED;
            default -> TicketEvent.Type.STATUS_CHANGED;
        };
        TicketEvent event = new TicketEvent(this, saved, eventType, actorEmail, oldStatus.name(), newStatus.name());
        if (oldCustom != null || newCustom != null) {
            // Only when a custom status is involved, so a built-in change's payload is as it was.
            event.withCustomStatuses(
                    oldCustom == null ? null : oldCustom.getSlug(),
                    newCustom == null ? null : newCustom.getSlug(),
                    oldCustom != null ? oldCustom.getCategory() : TicketStatuses.categoryOf(oldStatus),
                    newCustom != null ? newCustom.getCategory() : TicketStatuses.categoryOf(newStatus));
        }
        eventPublisher.publishEvent(event);
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket assign(Long ticketId, Long agentId, String actorEmail) {
        Ticket ticket = findById(ticketId);
        String oldAgent =
                ticket.getAssignedAgent() != null
                        ? ticket.getAssignedAgent().getName()
                        : "unassigned";
        boolean wasAssigned = ticket.getAssignedAgent() != null;

        if (agentId != null) {
            AgentProfile agent = agentRepository.findById(agentId)
                    .orElseThrow(() -> new EntityNotFoundException("Agent not found: " + agentId));
            if (access != null) {
                // The check reads the stored profile: a role changed earlier in this transaction counts.
                agentRepository.flush();
                access.assertAssignable(ticket, agent);
            }
            ticket.setAssignedAgent(agent);
            logActivity(
                    ticket,
                    "assigned",
                    "Ticket assigned to " + agent.getName(),
                    actorEmail,
                    oldAgent,
                    agent.getName());
        } else {
            ticket.setAssignedAgent(null);
            logActivity(
                    ticket, "unassigned", "Ticket unassigned", actorEmail, oldAgent, "unassigned");
        }

        Ticket saved = ticketRepository.save(ticket);
        if (agentId != null) {
            eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.ASSIGNED, actorEmail));
        } else if (wasAssigned) {
            // Unassigning is ticket.unassigned, never ticket.assigned.
            eventPublisher.publishEvent(
                    new TicketEvent(this, saved, TicketEvent.Type.UNASSIGNED, actorEmail, oldAgent, null));
        }
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Reply addReply(Long ticketId, String body, String authorName, String authorEmail,
                          String authorType, boolean internal) {
        return addReply(ticketId, body, authorName, authorEmail, authorType, internal, null);
    }

    /**
     * {@link #addReply(Long, String, String, String, String, boolean)} with {@code metadata} stored on
     * the reply before it is saved, so the reply event's listeners see it (the MCP server records
     * {@code source: mcp} this way).
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Reply addReply(Long ticketId, String body, String authorName, String authorEmail,
                          String authorType, boolean internal, java.util.Map<String, Object> metadata) {
        Ticket ticket = findById(ticketId);

        Reply reply = new Reply();
        reply.setTicket(ticket);
        reply.setBody(body);
        reply.setAuthorName(authorName);
        reply.setAuthorEmail(authorEmail);
        reply.setAuthorType(authorType);
        reply.setInternal(internal);
        reply.setEmailMessageId("<" + UUID.randomUUID() + "@escalated>");
        if (metadata != null && !metadata.isEmpty()) {
            reply.setMetadata(new java.util.LinkedHashMap<>(metadata));
        }

        Reply saved = replyRepository.save(reply);

        if ("agent".equals(authorType) && !internal && ticket.getFirstRespondedAt() == null) {
            ticket.setFirstRespondedAt(Instant.now());
            ticketRepository.save(ticket);
        }

        logActivity(
                ticket,
                "reply_added",
                (internal ? "Internal note" : "Reply") + " by " + authorName,
                authorEmail,
                null,
                null);
        eventPublisher.publishEvent(new ReplyEvent(this, saved, ReplyEvent.Type.CREATED, authorEmail));
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<Reply> getReplies(Long ticketId) {
        return replyRepository.findByTicketIdOrderByCreatedAtAsc(ticketId);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket addTag(Long ticketId, String tagName) {
        Ticket ticket = findById(ticketId);
        Tag tag = tagRepository.findByName(tagName).orElseGet(() -> {
            Tag newTag = new Tag();
            newTag.setName(tagName);
            return tagRepository.save(newTag);
        });
        boolean added = ticket.getTags().stream().noneMatch(t -> t.getId() != null && t.getId().equals(tag.getId()))
                && ticket.getTags().add(tag);
        Ticket saved = ticketRepository.save(ticket);
        if (added) {
            eventPublisher.publishEvent(
                    new TicketEvent(this, saved, TicketEvent.Type.TAG_ADDED, null, null, tag.getName()));
        }
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket removeTag(Long ticketId, Long tagId) {
        Ticket ticket = findById(ticketId);
        Tag removed = ticket.getTags().stream().filter(t -> t.getId().equals(tagId)).findFirst().orElse(null);
        ticket.getTags().removeIf(t -> t.getId().equals(tagId));
        Ticket saved = ticketRepository.save(ticket);
        if (removed != null) {
            eventPublisher.publishEvent(
                    new TicketEvent(this, saved, TicketEvent.Type.TAG_REMOVED, null, null, removed.getName()));
        }
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket snooze(Long ticketId, Instant until, String actorEmail) {
        Ticket ticket = findById(ticketId);
        ticket.setStatus(TicketStatus.SNOOZED);
        ticket.setSnoozedUntil(until);

        logActivity(ticket, "snoozed", "Ticket snoozed until " + until, actorEmail, null, null);
        Ticket saved = ticketRepository.save(ticket);
        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.SNOOZED, actorEmail));
        return saved;
    }

    /** Wakes a snoozed ticket now, as the scheduler does when its time comes: back to open. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket unsnooze(Long ticketId, String actorEmail) {
        Ticket ticket = findById(ticketId);
        if (ticket.getStatus() != TicketStatus.SNOOZED && ticket.getSnoozedUntil() == null) {
            return ticket;
        }
        if (ticket.getStatus() == TicketStatus.SNOOZED) {
            ticket.setStatus(TicketStatus.OPEN);
        }
        ticket.setSnoozedUntil(null);
        logActivity(ticket, "unsnoozed", "Ticket unsnoozed", actorEmail, null, null);
        Ticket saved = ticketRepository.save(ticket);
        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.UNSNOOZED, actorEmail));
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void wakeUpSnoozedTickets() {
        List<Ticket> snoozed = ticketRepository.findSnoozedTicketsDue(Instant.now());
        for (Ticket ticket : snoozed) {
            ticket.setStatus(TicketStatus.OPEN);
            ticket.setSnoozedUntil(null);
            ticketRepository.save(ticket);
            logActivity(
                    ticket, "unsnoozed", "Ticket automatically unsnoozed", "system", null, null);
            eventPublisher.publishEvent(
                    new TicketEvent(this, ticket, TicketEvent.Type.UNSNOOZED, "system"));
        }
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket merge(Long sourceTicketId, Long targetTicketId, String actorEmail) {
        Ticket source = findById(sourceTicketId);
        Ticket target = findById(targetTicketId);

        List<Reply> sourceReplies = replyRepository.findByTicketIdOrderByCreatedAtAsc(sourceTicketId);
        for (Reply reply : sourceReplies) {
            Reply merged = new Reply();
            merged.setTicket(target);
            merged.setBody("[Merged from " + source.getTicketNumber() + "] " + reply.getBody());
            merged.setAuthorName(reply.getAuthorName());
            merged.setAuthorEmail(reply.getAuthorEmail());
            merged.setAuthorType(reply.getAuthorType());
            merged.setInternal(reply.isInternal());
            replyRepository.save(merged);
        }

        source.setStatus(TicketStatus.MERGED);
        source.setMergedIntoTicketId(targetTicketId);
        ticketRepository.save(source);

        logActivity(
                source,
                "merged",
                "Ticket merged into " + target.getTicketNumber(),
                actorEmail,
                null,
                null);
        logActivity(
                target,
                "merge_target",
                "Ticket " + source.getTicketNumber() + " merged into this ticket",
                actorEmail,
                null,
                null);

        eventPublisher.publishEvent(new TicketEvent(this, source, TicketEvent.Type.MERGED, actorEmail));
        return target;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket split(Long ticketId, String newSubject, String replyIds, String actorEmail) {
        Ticket original = findById(ticketId);

        Ticket newTicket = new Ticket();
        newTicket.setSubject(newSubject);
        newTicket.setBody("Split from ticket " + original.getTicketNumber());
        newTicket.setRequesterName(original.getRequesterName());
        newTicket.setRequesterEmail(original.getRequesterEmail());
        newTicket.setPriority(original.getPriority());
        newTicket.setTicketNumber(generateTicketNumber());
        newTicket.setGuestAccessToken(UUID.randomUUID().toString());
        newTicket.setDepartment(original.getDepartment());
        newTicket.setAccountType(original.getAccountType());
        newTicket.setAccountId(original.getAccountId());
        newTicket.setTicketType(original.getTicketType());

        Ticket saved = ticketRepository.save(newTicket);

        if (replyIds != null && !replyIds.isEmpty()) {
            for (String replyIdStr : replyIds.split(",")) {
                Long replyId = Long.parseLong(replyIdStr.trim());
                replyRepository.findById(replyId).ifPresent(reply -> {
                    Reply splitReply = new Reply();
                    splitReply.setTicket(saved);
                    splitReply.setBody(reply.getBody());
                    splitReply.setAuthorName(reply.getAuthorName());
                    splitReply.setAuthorEmail(reply.getAuthorEmail());
                    splitReply.setAuthorType(reply.getAuthorType());
                    splitReply.setInternal(reply.isInternal());
                    replyRepository.save(splitReply);
                });
            }
        }

        logActivity(
                original,
                "split",
                "Ticket split into " + saved.getTicketNumber(),
                actorEmail,
                null,
                null);
        logActivity(
                saved,
                "split_from",
                "Split from ticket " + original.getTicketNumber(),
                actorEmail,
                null,
                null);

        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.SPLIT, actorEmail));
        return saved;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void delete(Long id, String actorEmail) {
        Ticket ticket = findById(id);
        auditLogService.log("delete", "Ticket", id, actorEmail, null, null);
        eventPublisher.publishEvent(new TicketEvent(this, ticket, TicketEvent.Type.DELETED, actorEmail));
        ticketRepository.delete(ticket);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Ticket findByGuestToken(String token) {
        return ticketRepository.findByGuestAccessToken(token)
                .orElseThrow(() -> new EntityNotFoundException("Ticket not found for guest token"));
    }

    /** The ticket as its guest sees it: public replies only, no staff detail. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public GuestTicketDto findGuestView(String token) {
        return GuestTicketDto.from(findByGuestToken(token));
    }

    /** The guest view of a ticket a grant has opened. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public GuestTicketDto guestView(Long ticketId) {
        return GuestTicketDto.from(findById(ticketId));
    }

    /** The public replies on a ticket a grant has opened. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<GuestReplyDto> guestReplies(Long ticketId) {
        return replyRepository.findByTicketIdAndInternalFalseOrderByCreatedAtAsc(ticketId).stream()
                .map(GuestReplyDto::from)
                .toList();
    }

    /**
     * What the widget's Check Status tab reads: reference, subject, status
     * (with label and colour), department name, created_at, and the 20 latest
     * public replies. No internal notes, no staff email addresses.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Map<String, Object> guestStatus(Long ticketId) {
        Ticket ticket = findById(ticketId);
        List<Reply> publicReplies = replyRepository.findByTicketIdAndInternalFalseOrderByCreatedAtAsc(ticketId);
        List<Map<String, Object>> replies = publicReplies
                .subList(Math.max(0, publicReplies.size() - 20), publicReplies.size()).stream()
                .map(reply -> {
                    Map<String, Object> entry = new java.util.LinkedHashMap<>();
                    entry.put("author", reply.getAuthorName());
                    entry.put("is_agent", "agent".equals(reply.getAuthorType()));
                    entry.put("body", reply.getBody());
                    entry.put("created_at", reply.getCreatedAt());
                    return entry;
                })
                .toList();
        String status = ticket.getStatus() == null ? "open" : ticket.getStatus().name().toLowerCase();
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        view.put("reference", ticket.getTicketNumber());
        view.put("subject", ticket.getSubject());
        view.put("status", status);
        view.put("status_label", statusLabel(status));
        view.put("status_color", statusColor(status));
        view.put("created_at", ticket.getCreatedAt());
        view.put("department", ticket.getDepartment() == null ? null : ticket.getDepartment().getName());
        view.put("replies", replies);
        return view;
    }

    /** Tickets a verified guest may look up: this reference, requested by this email. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<Ticket> findForGuestLookup(String reference, String email) {
        if (reference == null || reference.isBlank() || email == null || email.isBlank()) {
            return List.of();
        }
        return ticketRepository.findByTicketNumber(reference.trim()).stream()
                .filter(ticket -> ticket.getRequesterEmail() != null
                        && ticket.getRequesterEmail().trim().equalsIgnoreCase(email.trim()))
                .limit(20)
                .toList();
    }

    private static String statusLabel(String status) {
        String words = status.replace('_', ' ');
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    private static String statusColor(String status) {
        return switch (status) {
            case "open", "reopened" -> "#3B82F6";
            case "escalated" -> "#EF4444";
            case "live" -> "#06B6D4";
            case "waiting_on_customer", "snoozed" -> "#F59E0B";
            case "waiting_on_agent" -> "#F97316";
            case "in_progress" -> "#8B5CF6";
            case "resolved" -> "#10B981";
            case "closed", "merged" -> "#6B7280";
            default -> "#6B7280";
        };
    }

    /** The public replies on the guest's ticket. Internal notes are never included. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public List<GuestReplyDto> findGuestReplies(String token) {
        Ticket ticket = findByGuestToken(token);
        return replyRepository.findByTicketIdAndInternalFalseOrderByCreatedAtAsc(ticket.getId()).stream()
                .map(GuestReplyDto::from)
                .toList();
    }

    /** Moving streams preserves the existing SLA clock; applySlaPolicy explicitly reselects. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Ticket changeDepartment(Long id, Long departmentId, String actorEmail) {
        Ticket ticket = findById(id);
        var department =
                departmentId == null
                        ? null
                        : departments
                                .findById(departmentId)
                                .orElseThrow(
                                        () -> new EntityNotFoundException("Department not found"));
        Long oldDepartmentId = ticket.getDepartment() == null ? null : ticket.getDepartment().getId();
        if (java.util.Objects.equals(oldDepartmentId, departmentId)) {
            return ticket;
        }
        java.util.function.Supplier<Ticket> change =
                () -> {
                    if (access != null && ticket.getAssignedAgent() != null) {
                        // The check reads the stored profile: a role changed earlier in this transaction counts.
                        agentRepository.flush();
                    }
                    ticket.setDepartment(department);
                    if (access != null
                            && ticket.getAssignedAgent() != null
                            && !access.canAssign(ticket, ticket.getAssignedAgent())) {
                        ticket.setAssignedAgent(null);
                    }
                    logActivity(
                            ticket,
                            "department_changed",
                            "Department changed",
                            actorEmail,
                            null,
                            String.valueOf(departmentId));
                    return ticketRepository.saveAndFlush(ticket);
                };
        Ticket saved = access == null ? change.get() : access.withoutRestriction(change);
        eventPublisher.publishEvent(new TicketEvent(this, saved, TicketEvent.Type.DEPARTMENT_CHANGED, actorEmail,
                oldDepartmentId == null ? null : String.valueOf(oldDepartmentId),
                departmentId == null ? null : String.valueOf(departmentId)));
        return saved;
    }

    /**
     * The next free {@code ESC-} number: the ticket count plus one, as before, stepping past numbers
     * still taken once tickets have been deleted (the data retention purge deletes closed ones).
     */
    private String generateTicketNumber() {
        long next = unrestricted(ticketRepository::count) + 1;
        while (true) {
            String number = "ESC-" + String.format("%06d", next);
            if (!unrestricted(() -> ticketRepository.findByTicketNumber(number).isPresent())) {
                return number;
            }
            next++;
        }
    }

    private <T> T unrestricted(java.util.function.Supplier<T> query) {
        return access == null ? query.get() : access.withoutRestriction(query);
    }

    private void logActivity(Ticket ticket, String type, String description,
                             String actorEmail, String oldValue, String newValue) {
        TicketActivity activity = new TicketActivity();
        activity.setTicket(ticket);
        activity.setType(type);
        activity.setDescription(description);
        activity.setActorEmail(actorEmail);
        activity.setOldValue(oldValue);
        activity.setNewValue(newValue);
        activityRepository.save(activity);
    }
}
