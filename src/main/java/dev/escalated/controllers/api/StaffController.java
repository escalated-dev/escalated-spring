package dev.escalated.controllers.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Department;
import dev.escalated.models.Macro;
import dev.escalated.models.Reply;
import dev.escalated.models.Tag;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketFollower;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.CannedResponseRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.MacroRepository;
import dev.escalated.repositories.TagRepository;
import dev.escalated.repositories.TicketFollowerRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.security.AccessControl;
import dev.escalated.security.RoutePermissions;
import dev.escalated.security.TicketAccess;
import dev.escalated.services.ExtensionService;
import dev.escalated.services.MacroService;
import dev.escalated.services.TicketService;
import dev.escalated.services.TicketStatuses;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.criteria.Predicate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Versioned bearer endpoints. Keep entities and their private fields off the wire. */
@RestController
@RequestMapping("/escalated/api/v1")
@Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
public class StaffController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final TicketService tickets;
    private final TicketRepository repository;
    private final AgentProfileRepository agents;
    private final DepartmentRepository departments;
    private final CannedResponseRepository canned;
    private final MacroRepository macros;
    private final MacroService actions;
    private final TicketFollowerRepository followers;
    private final TagRepository tags;
    private final AccessControl access;
    private final TicketAccess visibility;
    private final TicketStatuses statuses;

    public StaffController(TicketService tickets, TicketRepository repository, AgentProfileRepository agents,
            DepartmentRepository departments, CannedResponseRepository canned, MacroRepository macros,
            MacroService actions, TicketFollowerRepository followers, TagRepository tags, AccessControl access,
            TicketAccess visibility, TicketStatuses statuses) {
        this.tickets = tickets;
        this.repository = repository;
        this.agents = agents;
        this.departments = departments;
        this.canned = canned;
        this.macros = macros;
        this.actions = actions;
        this.followers = followers;
        this.tags = tags;
        this.access = access;
        this.visibility = visibility;
        this.statuses = statuses;
    }

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<?> missing() {
        return ResponseEntity.status(404).body(Map.of("message", "Ticket not found."));
    }

    private ResponseEntity<?> invalid(String key) {
        return ResponseEntity.status(422).body(Map.of("message", "Invalid request.",
                "errors", Map.of(key, List.of("Invalid " + key + "."))));
    }

    /** A JSON integer, or a string of digits; null for anything else. */
    private static Long integer(Object value) {
        if (value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof String text && text.matches("\\d{1,18}")) {
            return Long.valueOf(text);
        }
        return null;
    }

    private static Long id(Object value) {
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private AgentProfile owner(Authentication auth) {
        return agents.findByEmail(auth.getName()).filter(ExtensionService::staff).orElseThrow(EntityNotFoundException::new);
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static String label(String value) {
        return Character.toUpperCase(value.charAt(0)) + value.substring(1).replace('_', ' ');
    }

    private static TicketPriority priority(String value) {
        return Arrays.stream(TicketPriority.values()).filter(p -> lower(p).equals(value)).findFirst().orElse(null);
    }

    private static Map<String, Object> user(AgentProfile agent) {
        return agent == null ? null : Map.of("id", agent.getId(), "name", agent.getName(), "email", agent.getEmail());
    }

    private Map<String, Object> reply(Reply value) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", value.getId());
        row.put("body", value.getBody());
        row.put("is_internal_note", value.isInternal());
        row.put("is_pinned", false);
        var author = value.getAuthorEmail() == null ? null : agents.findByEmail(value.getAuthorEmail()).orElse(null);
        row.put("author", author == null ? null : user(author));
        row.put("created_at", value.getCreatedAt());
        return row;
    }

    private Map<String, Object> present(Ticket t, String actor, boolean detail) {
        var row = new LinkedHashMap<String, Object>();
        row.put("id", t.getId());
        row.put("reference", t.getTicketNumber());
        row.put("ticket_type", t.getTicketType() == null ? "question" : t.getTicketType());
        row.put("subject", t.getSubject());
        row.put("status", lower(t.getStatus()));
        row.put("status_label", t.getCustomStatus() == null ? label(lower(t.getStatus())) : t.getCustomStatus().getLabel());
        row.put("priority", lower(t.getPriority()));
        row.put("priority_label", label(lower(t.getPriority())));
        var customer = new LinkedHashMap<String, Object>();
        customer.put("name", t.getRequesterName());
        customer.put("email", t.getRequesterEmail());
        customer.put("kind", t.getContact() == null ? "guest" : "contact");
        customer.put("id", t.getContact() == null ? null : t.getContact().getId());
        row.put("requester", customer);
        row.put("assignee", user(t.getAssignedAgent()));
        var department = t.getDepartment();
        row.put("department", department == null ? null : Map.of("id", department.getId(), "name", department.getName()));
        var now = Instant.now();
        boolean first = t.getSlaFirstResponseDueAt() != null && t.getSlaFirstResponseDueAt()
                .isBefore(t.getFirstRespondedAt() == null ? now : t.getFirstRespondedAt());
        boolean late = t.getSlaDueAt() != null && t.getSlaDueAt().isBefore(t.getResolvedAt() == null ? now : t.getResolvedAt());
        row.put("sla_breached", first || late);
        row.put("last_reply_at", t.getLastReplyAt());
        row.put("last_customer_reply_at", t.getLastCustomerActivityAt());
        row.put("created_at", t.getCreatedAt());
        row.put("updated_at", t.getUpdatedAt());
        if (!detail) {
            return row;
        }
        row.put("description", t.getBody());
        row.put("metadata", t.getMetadata());
        row.put("external_reference", t.getMetadata() == null ? null : t.getMetadata().get("external_reference"));
        row.put("channel", t.getChannel() == null ? "web" : t.getChannel());
        row.put("tags", t.getTags().stream().map(tag -> Map.of("id", tag.getId(), "name", tag.getName(),
                "color", Objects.requireNonNullElse(tag.getColor(), "#64748b"))).toList());
        var sla = new LinkedHashMap<String, Object>();
        sla.put("first_response_due_at", t.getSlaFirstResponseDueAt());
        sla.put("first_response_at", t.getFirstRespondedAt());
        sla.put("first_response_breached", first);
        sla.put("resolution_due_at", t.getSlaDueAt());
        sla.put("resolution_breached", late);
        row.put("sla", sla);
        var following = followers.findByTicketId(t.getId());
        row.put("followers_count", following.size());
        row.put("is_following", following.stream().anyMatch(f -> f.getUserId().equals(actor)));
        row.put("custom_actions", List.of());
        row.put("resolved_at", t.getResolvedAt());
        row.put("closed_at", t.getClosedAt());
        row.put("replies", tickets.getReplies(t.getId()).stream().map(this::reply).toList());
        return row;
    }

    private static final Map<String, String> SORT = Map.of("created_at", "createdAt", "updated_at", "updatedAt",
            "reference", "ticketNumber", "priority", "priority", "status", "status", "subject", "subject",
            "department_id", "department.id", "assigned_to", "assignedAgent.id", "closed_at", "closedAt", "resolved_at", "resolvedAt");

    @GetMapping("/tickets")
    public ResponseEntity<?> index(@RequestParam MultiValueMap<String, String> params, Authentication auth) {
        long page = id(params.containsKey("page") ? params.getFirst("page") : 1);
        long size = id(params.containsKey("per_page") ? params.getFirst("per_page") : 15);
        if (size < 1 || size > 100) {
            return invalid("per_page");
        }
        if (page < 1 || page > Integer.MAX_VALUE / size) {
            return invalid("page");
        }
        var since = params.getFirst("updated_since");
        Instant cutoff;
        try {
            cutoff = since == null ? null : OffsetDateTime.parse(since).toInstant();
        } catch (DateTimeParseException e) {
            return invalid("updated_since");
        }
        var status = params.getFirst("status");
        var priority = params.getFirst("priority");
        if (status != null && TicketStatuses.builtIn(status) == null) {
            return invalid("status");
        }
        if (priority != null && priority(priority) == null) {
            return invalid("priority");
        }
        var sort = params.getFirst("sort_by");
        if (sort != null && !SORT.containsKey(sort)) {
            return invalid("sort_by");
        }
        var direction = "asc".equals(params.getFirst("sort_dir")) ? Sort.Direction.ASC : Sort.Direction.DESC;
        var order = Sort.by(direction, SORT.get(sort == null ? "created_at" : sort), "id");
        var tagIds = params.getOrDefault("tag_ids[]", List.of()).stream().map(StaffController::id).toList();
        var actor = auth.getName();
        Specification<Ticket> filter = (root, query, cb) -> {
            List<Predicate> all = new ArrayList<>();
            if (status != null) {
                all.add(cb.equal(root.get("status"), TicketStatuses.builtIn(status)));
            }
            if (priority != null) {
                all.add(cb.equal(root.get("priority"), priority(priority)));
            }
            if (cutoff != null) {
                all.add(cb.greaterThanOrEqualTo(root.get("updatedAt"), cutoff));
            }
            if (params.containsKey("ticket_type")) {
                all.add(cb.equal(root.get("ticketType"), params.getFirst("ticket_type")));
            }
            if (params.containsKey("department_id")) {
                all.add(cb.equal(root.get("department").get("id"), id(params.getFirst("department_id"))));
            }
            if (params.containsKey("assigned_to")) {
                all.add(cb.equal(root.get("assignedAgent").get("id"), id(params.getFirst("assigned_to"))));
            }
            if ("1".equals(params.getFirst("unassigned"))) {
                all.add(cb.isNull(root.get("assignedAgent")));
            }
            if ("1".equals(params.getFirst("open"))) {
                all.add(cb.not(root.get("status").in(TicketStatus.CLOSED, TicketStatus.RESOLVED)));
            }
            if ("1".equals(params.getFirst("following"))) {
                var sub = query.subquery(Long.class);
                var follower = sub.from(TicketFollower.class);
                sub.select(follower.get("ticketId")).where(cb.equal(follower.get("userId"), actor));
                all.add(root.get("id").in(sub));
            }
            if ("1".equals(params.getFirst("sla_breached"))) {
                var now = Instant.now();
                all.add(cb.or(cb.lessThan(root.<Instant>get("slaFirstResponseDueAt"), cb.coalesce(root.get("firstRespondedAt"), now)),
                        cb.lessThan(root.<Instant>get("slaDueAt"), cb.coalesce(root.get("resolvedAt"), now))));
            }
            if (!tagIds.isEmpty()) {
                query.distinct(true);
                all.add(root.join("tags").get("id").in(tagIds));
            }
            if (params.containsKey("search")) {
                String term = params.getFirst("search").toLowerCase(Locale.ROOT);
                all.add(cb.or(List.of("subject", "body", "ticketNumber", "requesterName", "requesterEmail").stream()
                        .map(field -> cb.gt(cb.locate(cb.lower(root.get(field)), term), 0)).toArray(Predicate[]::new)));
            }
            return cb.and(all.toArray(Predicate[]::new));
        };
        var result = repository.findAll(filter, PageRequest.of((int) page - 1, (int) size, order));
        return ResponseEntity.ok(Map.of("data", result.stream().map(t -> present(t, actor, false)).toList(),
                "meta", Map.of("total", result.getTotalElements(), "current_page", page, "per_page", size,
                        "last_page", Math.max(1, result.getTotalPages()))));
    }

    @GetMapping("/tickets/{reference}")
    public ResponseEntity<?> show(@PathVariable String reference, Authentication auth) {
        return ResponseEntity.ok(Map.of("data", present(tickets.findByTicketNumber(reference), auth.getName(), true)));
    }

    @PostMapping("/tickets")
    public ResponseEntity<?> create(@RequestBody Map<String, Object> input, Authentication auth) {
        if (!(input.get("subject") instanceof String subject) || subject.isBlank() || subject.length() > 255) {
            return invalid("subject");
        }
        if (!(input.get("description") instanceof String body) || body.isBlank() || body.length() > 65535) {
            return invalid("description");
        }
        TicketPriority level = priority(String.valueOf(input.getOrDefault("priority", "medium")));
        if (level == null) {
            return invalid("priority");
        }
        String type = String.valueOf(input.getOrDefault("ticket_type", "question"));
        if (!List.of("question", "incident", "task", "problem").contains(type)) {
            return invalid("ticket_type");
        }
        Long department = input.get("department_id") == null ? null : id(input.get("department_id"));
        if (department != null && departments.findById(department).filter(Department::isActive).isEmpty()) {
            return invalid("department_id");
        }
        AgentProfile requester = owner(auth);
        String name = requester.getName();
        String email = requester.getEmail();
        if (input.get("requester") instanceof Map<?, ?> person) {
            if (person.get("id") != null) {
                var existing = agents.findById(id(person.get("id")));
                if (existing.isEmpty()) {
                    return invalid("requester");
                }
                name = existing.get().getName();
                email = existing.get().getEmail();
            } else if (person.get("name") instanceof String n && person.get("email") instanceof String e &&
                    !n.isBlank() && n.length() <= 255 && e.length() <= 255 && e.matches("[^@\\s]+@[^@\\s]+")) {
                name = n;
                email = e;
            } else {
                return invalid("requester");
            }
        } else if (input.get("requester") != null) {
            return invalid("requester");
        }
        var metadata = new LinkedHashMap<String, Object>();
        if (input.get("metadata") instanceof Map<?, ?> entries) {
            entries.forEach((k, v) -> metadata.put(k.toString(), v));
        } else if (input.get("metadata") != null) {
            return invalid("metadata");
        }
        if (input.get("external_reference") != null) {
            if (!(input.get("external_reference") instanceof String ref) || ref.length() > 255) {
                return invalid("external_reference");
            }
            metadata.put("external_reference", ref);
        }
        if (!(input.getOrDefault("tags", List.of()) instanceof List<?> rawTags)) {
            return invalid("tags");
        }
        var ids = rawTags.stream().map(StaffController::id).distinct().toList();
        var selected = tags.findAllById(ids);
        if (selected.size() != ids.size()) {
            return invalid("tags");
        }
        var created = tickets.create(subject, body, name, email, level, department, type, metadata, "web");
        if (department != null) {
            created.setDepartment(departments.getReferenceById(department));
        }
        for (Tag tag : selected) {
            tickets.addTag(created.getId(), tag.getName());
        }
        return ResponseEntity.status(201).body(Map.of("data", present(created, auth.getName(), true)));
    }

    @PatchMapping("/tickets/{reference}/status")
    public ResponseEntity<?> status(@PathVariable String reference, @RequestBody Map<String, Object> input, Authentication auth) {
        var ticket = tickets.findByTicketNumber(reference);
        var status = input.get("status");
        if (!(status instanceof String value)) {
            return invalid("status");
        }
        var target = TicketStatuses.builtIn(value);
        if (target == null || !lower(target).equals(value)) {
            return invalid("status");
        }
        if (target != ticket.getStatus()) {
            if (target == TicketStatus.LIVE || target == TicketStatus.SNOOZED || target == TicketStatus.MERGED
                    || ticket.getStatus() == TicketStatus.MERGED) {
                return invalid("status");
            }
            tickets.changeStatus(ticket.getId(), target, auth.getName());
        }
        return ResponseEntity.ok(Map.of("message", "Status updated.", "status", value));
    }

    @PatchMapping("/tickets/{reference}/priority")
    public ResponseEntity<?> priority(@PathVariable String reference, @RequestBody Map<String, Object> input) {
        var ticket = tickets.findByTicketNumber(reference);
        var target = priority(String.valueOf(input.get("priority")));
        if (target == null) {
            return invalid("priority");
        }
        if (ticket.getPriority() != target) {
            tickets.update(ticket.getId(), null, null, target);
        }
        return ResponseEntity.ok(Map.of("message", "Priority updated.", "priority", lower(target)));
    }

    @PostMapping("/tickets/{reference}/reply")
    public ResponseEntity<?> reply(@PathVariable String reference, @RequestBody Map<String, Object> input, Authentication auth) {
        var ticket = tickets.findByTicketNumber(reference);
        var agent = owner(auth);
        if (!(input.get("body") instanceof String text) || text.isBlank() || text.length() > 65535) {
            return invalid("body");
        }
        if (!(input.getOrDefault("is_internal_note", false) instanceof Boolean note)) {
            return invalid("is_internal_note");
        }
        var saved = tickets.addReply(ticket.getId(), text, agent.getName(), agent.getEmail(), "agent", note);
        return ResponseEntity.status(201).body(Map.of("data", reply(saved)));
    }

    private boolean eligible(Ticket ticket, Long id) {
        return agents.findById(id).filter(ExtensionService::staff).filter(a -> visibility.canAssign(ticket, a)).isPresent();
    }

    @PostMapping("/tickets/{reference}/assign")
    public ResponseEntity<?> assign(@PathVariable String reference, @RequestBody Map<String, Object> input, Authentication auth) {
        var ticket = tickets.findByTicketNumber(reference);
        var agent = id(input.get("agent_id"));
        if (!eligible(ticket, agent)) {
            return invalid("agent_id");
        }
        tickets.assign(ticket.getId(), agent, auth.getName());
        return ResponseEntity.ok(Map.of("message", "Ticket assigned."));
    }

    @DeleteMapping("/tickets/{reference}")
    public ResponseEntity<?> delete(@PathVariable String reference, Authentication auth) {
        tickets.delete(tickets.findByTicketNumber(reference).getId(), auth.getName());
        return ResponseEntity.ok(Map.of("message", "Ticket deleted."));
    }

    @GetMapping("/agents")
    public ResponseEntity<?> agents() {
        return ResponseEntity.ok(Map.of("data", agents.findByActiveTrueOrderByName().stream()
                .filter(ExtensionService::staff).map(StaffController::user).toList()));
    }

    @GetMapping("/departments")
    public ResponseEntity<?> departments() {
        return ResponseEntity.ok(Map.of("data", departments.findByActiveTrueOrderBySortOrderAsc().stream().map(d -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", d.getId());
            row.put("name", d.getName());
            row.put("description", d.getDescription());
            row.put("is_active", d.isActive());
            return row;
        }).toList()));
    }

    @GetMapping("/canned-responses")
    public ResponseEntity<?> canned(Authentication auth) {
        return ResponseEntity.ok(Map.of("data", canned.findAccessibleByAgent(owner(auth).getId()).stream()
                .map(c -> Map.of("id", c.getId(), "title", c.getTitle(), "body", c.getContent())).toList()));
    }

    private List<Map<String, String>> steps(Macro macro) {
        try {
            List<Map<String, String>> commands = JSON.readValue(macro.getActions(), new TypeReference<>() {});
            for (var step : commands) {
                step.put("type", switch (step.get("type")) {
                    case "set_priority" -> "priority";
                    case "set_status" -> "status";
                    case "add_reply" -> "reply";
                    case "add_internal_note" -> "note";
                    default -> step.get("type");
                });
            }
            return commands;
        } catch (java.io.IOException | NullPointerException e) {
            return List.of();
        }
    }

    @GetMapping("/macros")
    public ResponseEntity<?> macros(Authentication auth) {
        var list = macros.findAccessibleByAgent(owner(auth).getId()).stream().filter(Macro::isActive)
                .map(m -> Map.of("id", m.getId(), "name", m.getName(), "order", m.getSortOrder(), "actions", steps(m))).toList();
        return ResponseEntity.ok(Map.of("data", list));
    }

    @PostMapping("/tickets/{reference}/macro")
    public ResponseEntity<?> apply(@PathVariable String reference, @RequestBody Map<String, Object> input, Authentication auth) {
        var ticket = tickets.findByTicketNumber(reference);
        Long wanted = integer(input.get("macro_id"));
        if (wanted == null) {
            return invalid("macro_id");
        }
        var macro = macros.findAccessibleByAgent(owner(auth).getId()).stream().filter(Macro::isActive)
                .filter(m -> wanted.equals(m.getId())).findFirst().orElse(null);
        if (macro == null) {
            // Unknown, or neither shared nor the caller's: the same 404 either way.
            return ResponseEntity.status(404).body(Map.of("message", "Macro not found."));
        }
        var grants = access.staffPermissions(auth);
        var commands = steps(macro);
        if (commands.isEmpty()) {
            return invalid("macro_id");
        }
        for (var step : commands) {
            String value = step.getOrDefault("value", "");
            String type = step.get("type");
            String permission = switch (type) {
                case "assign" -> "ticket.assign";
                case "reply" -> "reply.create";
                case "note" -> "reply.create_internal";
                case "status" -> RoutePermissions.CLOSING_STATUSES.contains(value.trim().toLowerCase(Locale.ROOT))
                        || statuses.custom(value).map(s -> "solved".equals(s.getCategory())).orElse(false)
                        ? "ticket.close" : "ticket.edit";
                default -> "ticket.edit";
            };
            if (grants != null && !grants.contains(permission)) {
                return ResponseEntity.status(403).body(Map.of("message", "This action is unauthorized."));
            }
            if ("assign".equals(type) && !eligible(ticket, id(value))) {
                return invalid("agent_id");
            }
        }
        actions.applyMacro(macro.getId(), ticket.getId(), auth.getName());
        return ResponseEntity.ok(Map.of("message", "Macro \"" + macro.getName() + "\" applied."));
    }
}
