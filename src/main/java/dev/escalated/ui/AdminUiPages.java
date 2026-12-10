package dev.escalated.ui;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.Department;
import dev.escalated.models.Tag;
import dev.escalated.models.Ticket;
import dev.escalated.models.Workflow;
import dev.escalated.models.WorkflowLog;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TagRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.repositories.WorkflowLogRepository;
import dev.escalated.repositories.WorkflowRepository;
import dev.escalated.services.SettingsService;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.services.email.InboundEmailSettings;
import dev.escalated.services.email.InboundEmailSettings.ReplyKind;
import dev.escalated.widget.WidgetOrigins;
import jakarta.persistence.EntityNotFoundException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The admin pages' props and the writes that have no admin service of their own: settings,
 * departments and tags, as escalated-laravel's {@code Admin\SettingsController},
 * {@code DepartmentController} and {@code TagController}.
 */
@Service
@ConditionalOnProperty(prefix = "escalated.ui", name = "enabled", havingValue = "true")
public class AdminUiPages {

    /**
     * The settings this port stores and honours: what {@code supported_settings} lists, so the
     * shared Settings page shows only these controls.
     */
    public static final List<String> SUPPORTED_SETTINGS = List.of(
            "allow_customer_close", "show_powered_by",
            "widget_color", "widget_position", "widget_greeting", WidgetOrigins.SETTING, "two_factor_required");

    private static final Set<String> BOOLEAN_SETTINGS = Set.of("allow_customer_close", "show_powered_by", "two_factor_required",
            InboundEmailSettings.AGENT_REPLIES_ENABLED, InboundEmailSettings.AGENT_REPLIES_REQUIRE_AUTHENTICATION,
            InboundEmailSettings.AGENT_REPLIES_NOTIFY_ON_REJECTION, InboundEmailSettings.STRIP_QUOTED_REQUESTER_REPLIES);
    private static final Pattern HEX_COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Pattern DOMAIN_NAME =
            Pattern.compile("^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9-]{2,63}$");
    private static final Pattern AUTHSERV_ID = Pattern.compile("^[a-z0-9](?:[a-z0-9._-]{0,251}[a-z0-9])?$");

    /** Shown in the Replies by Email section while the options cannot work. */
    public static final String AGENT_REPLIES_NOTICE = "Replies by email need an inbound secret. Set "
            + "escalated.email.inbound-secret in the application configuration to receive email and to turn "
            + "these options on here.";

    private final SettingsService settings;
    private final DepartmentRepository departments;
    private final TagRepository tags;
    private final TicketRepository tickets;
    private final WorkflowLogRepository workflowLogs;
    private final WorkflowRepository workflowRepository;
    private InboundEmailSettings replySettings;

    /** How many executions the Logs page shows, newest first (Laravel's {@code LOGS_LIMIT}). */
    public static final int LOGS_LIMIT = 100;

    public AdminUiPages(SettingsService settings, DepartmentRepository departments, TagRepository tags,
                        TicketRepository tickets, WorkflowLogRepository workflowLogs,
                        WorkflowRepository workflowRepository) {
        this.settings = settings;
        this.departments = departments;
        this.tags = tags;
        this.tickets = tickets;
        this.workflowLogs = workflowLogs;
        this.workflowRepository = workflowRepository;
    }

    /** The reply-by-email options (docs/agent-email-replies.md); without them the page does not offer them. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReplySettings(InboundEmailSettings replySettings) {
        this.replySettings = replySettings;
    }

    /**
     * Whether inbound email can work, so its options mean something: the webhook and the reply
     * addresses both need {@code escalated.email.inbound-secret}.
     */
    private boolean inboundReady() {
        return replySettings != null && !replySettings.inboundSecret().isEmpty();
    }

    /**
     * The {@code supported_settings} prop: {@link #SUPPORTED_SETTINGS}, and the reply-by-email
     * options while an inbound secret is set.
     */
    public List<String> supportedSettings() {
        List<String> keys = new ArrayList<>(SUPPORTED_SETTINGS);
        if (inboundReady()) {
            keys.addAll(InboundEmailSettings.AGENT_REPLY_KEYS);
            keys.addAll(InboundEmailSettings.REPLY_HANDLING_KEYS);
        }
        return keys;
    }

    /** Tickets carrying the tag, by query: Hibernate cannot load a filtered tag's ticket collection. */
    private static Specification<Ticket> taggedWith(Long tagId) {
        return (root, query, cb) -> cb.equal(root.join("tags").get("id"), tagId);
    }

    private static Specification<Ticket> inDepartment(Long departmentId) {
        return (root, query, cb) -> cb.equal(root.get("department").get("id"), departmentId);
    }

    // ── Settings ────────────────────────────────────────────────────────

    public Map<String, Object> settings() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("allow_customer_close", bool("allow_customer_close", true));
        values.put("show_powered_by", bool("show_powered_by", true));
        values.put("widget_color", settings.getOrDefault("widget_color", "#4F46E5"));
        values.put("widget_position", settings.getOrDefault("widget_position", "bottom-right"));
        values.put("widget_greeting", settings.getOrDefault("widget_greeting", "Hi there! How can we help?"));
        values.put(WidgetOrigins.SETTING, settings.getOrDefault(WidgetOrigins.SETTING, ""));
        values.put("two_factor_required", bool("two_factor_required", false));
        if (inboundReady()) {
            values.put(InboundEmailSettings.AGENT_REPLIES_ENABLED, replySettings.agentRepliesEnabled());
            values.put(InboundEmailSettings.AGENT_REPLIES_REQUIRE_AUTHENTICATION,
                    replySettings.agentRepliesRequireAuthentication());
            values.put(InboundEmailSettings.AGENT_REPLIES_ALLOWED_DOMAINS,
                    String.join(", ", replySettings.agentRepliesAllowedDomains()));
            values.put(InboundEmailSettings.AGENT_REPLIES_NOTIFY_ON_REJECTION,
                    replySettings.agentRepliesNotifyOnRejection());
            values.put(InboundEmailSettings.AGENT_REPLIES_TRUSTED_AUTHSERV_IDS,
                    String.join(", ", replySettings.trustedAuthservIds()));
            values.put(InboundEmailSettings.REOPEN_ON_REQUESTER_REPLY, replySettings.reopenOnReply(ReplyKind.REQUESTER));
            values.put(InboundEmailSettings.REOPEN_ON_AGENT_REPLY, replySettings.reopenOnReply(ReplyKind.AGENT));
            values.put(InboundEmailSettings.STRIP_QUOTED_REQUESTER_REPLIES, replySettings.stripQuotedRequesterReplies());
        }

        Map<String, Object> props = new LinkedHashMap<>();
        props.put("settings", values);
        props.put("supported_settings", supportedSettings());
        // Why the Replies by Email options are missing (shared page, escalated #282).
        props.put("agent_replies_notice", replySettings == null || inboundReady() ? null : AGENT_REPLIES_NOTICE);
        return props;
    }

    /** Validates every supported key given, then saves them; keys this port does not store are ignored. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void saveSettings(UiInput input) {
        Map<String, List<String>> errors = new LinkedHashMap<>();
        Map<String, String> save = new LinkedHashMap<>();
        for (String key : supportedSettings()) {
            if (!input.has(key)) {
                continue;
            }
            Object raw = input.raw(key);
            String value = raw == null ? "" : String.valueOf(raw).trim();
            if (BOOLEAN_SETTINGS.contains(key)) {
                if (!Set.of("true", "false", "1", "0").contains(value.toLowerCase(java.util.Locale.ROOT))) {
                    errors.put(key, List.of("The " + key.replace('_', ' ') + " field must be true or false."));
                    continue;
                }
                save.put(key, input.bool(key, false) ? "1" : "0");
            } else if ("widget_color".equals(key) && !HEX_COLOR.matcher(value).matches()) {
                errors.put(key, List.of("The widget color field format is invalid."));
            } else if ("widget_position".equals(key) && !Set.of("bottom-right", "bottom-left").contains(value)) {
                errors.put(key, List.of("The selected widget position is invalid."));
            } else if ("widget_greeting".equals(key) && value.length() > 255) {
                errors.put(key, List.of("The widget greeting field must not be greater than 255 characters."));
            } else if (WidgetOrigins.SETTING.equals(key) && !WidgetOrigins.invalidEntries(value).isEmpty()) {
                errors.put(key, List.of("Not an origin such as https://shop.example.com: "
                        + String.join(", ", WidgetOrigins.invalidEntries(value))));
            } else if (InboundEmailSettings.REOPEN_ON_REQUESTER_REPLY.equals(key)
                    || InboundEmailSettings.REOPEN_ON_AGENT_REPLY.equals(key)) {
                if (InboundEmailSettings.isReopenMode(value)) {
                    save.put(key, value);
                } else {
                    errors.put(key, List.of("The selected " + key.replace('_', ' ') + " is invalid."));
                }
            } else if (InboundEmailSettings.AGENT_REPLIES_ALLOWED_DOMAINS.equals(key)
                    || InboundEmailSettings.AGENT_REPLIES_TRUSTED_AUTHSERV_IDS.equals(key)) {
                String error = listError(key, value);
                if (error != null) {
                    errors.put(key, List.of(error));
                } else {
                    save.put(key, String.join(", ", InboundEmailSettings.parseList(value)));
                }
            } else {
                save.put(key, value);
            }
        }
        if (!errors.isEmpty()) {
            throw new ValidationFailedException(errors);
        }
        save.forEach((key, value) -> settings.set(key, value, groupOf(key)));
    }

    private static String groupOf(String key) {
        return InboundEmailSettings.AGENT_REPLY_KEYS.contains(key) || InboundEmailSettings.REPLY_HANDLING_KEYS.contains(key)
                ? InboundEmailSettings.GROUP
                : "general";
    }

    /** What is wrong with an allowed-domains or trusted-servers list, or null. */
    private static String listError(String key, String value) {
        if (value.length() > 2000) {
            return "The " + key.replace('_', ' ') + " field must not be greater than 2000 characters.";
        }
        boolean domains = InboundEmailSettings.AGENT_REPLIES_ALLOWED_DOMAINS.equals(key);
        for (String item : InboundEmailSettings.parseList(value)) {
            if (!(domains ? DOMAIN_NAME : AUTHSERV_ID).matcher(item).matches()) {
                return domains ? "\"" + item + "\" is not a domain name." : "\"" + item + "\" is not a mail server name.";
            }
        }
        return null;
    }

    // ── Workflow logs ───────────────────────────────────────────────────

    /**
     * The newest {@value #LOGS_LIMIT} workflow executions, all workflows or {@code workflowId}'s,
     * as Laravel's {@code WorkflowController::logs}: {@code actions_executed} is a count, the actions
     * go out as {@code action_details}; {@code workflows} feeds the page's filter.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Map<String, Object> workflowLogs(Long workflowId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        PageRequest newest = PageRequest.of(0, LOGS_LIMIT);
        List<WorkflowLog> recent = workflowId == null ? workflowLogs.findRecent(newest)
                : workflowLogs.findRecentForWorkflow(workflowId, newest);
        for (WorkflowLog log : recent) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", log.getId());
            row.put("workflow_id", log.getWorkflow() == null ? null : log.getWorkflow().getId());
            row.put("ticket_id", log.getTicket() == null ? null : log.getTicket().getId());
            row.put("trigger_event", log.getTriggerEvent());
            row.put("event", log.getEvent());
            row.put("workflow_name", log.getWorkflowName());
            row.put("ticket_reference", log.getTicketReference());
            row.put("conditions_matched", log.isConditionsMatched());
            row.put("matched", log.isMatched());
            row.put("actions_executed", log.getActionsExecutedCount());
            row.put("action_details", log.getActionDetails());
            row.put("error_message", log.getErrorMessage());
            row.put("status", log.getStatus());
            row.put("duration_ms", log.getDurationMs());
            row.put("started_at", UiPresenter.iso(log.getStartedAt()));
            row.put("completed_at", UiPresenter.iso(log.getCompletedAt()));
            row.put("created_at", UiPresenter.iso(log.getCreatedAt()));
            rows.add(row);
        }
        List<Map<String, Object>> options = new ArrayList<>();
        for (Workflow workflow : workflowRepository.findAllByOrderByPositionAscNameAsc()) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("id", workflow.getId());
            option.put("name", workflow.getName());
            options.add(option);
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("logs", rows);
        props.put("workflows", options);
        return props;
    }

    // ── Departments ─────────────────────────────────────────────────────

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Map<String, Object> departments() {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Department> all = new ArrayList<>(departments.findAll());
        all.sort(Comparator.comparingInt(Department::getSortOrder).thenComparing(Department::getName));
        for (Department department : all) {
            Map<String, Object> row = department(department);
            row.put("tickets_count", tickets.count(inDepartment(department.getId())));
            row.put("agents_count", department.getAgents().size());
            rows.add(row);
        }
        return Map.of("departments", rows);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Map<String, Object> department(Long id) {
        return Map.of("department", department(findDepartment(id)));
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void saveDepartment(Long id, UiInput input) {
        String name = input.requiredString("name", 255);
        String description = input.string("description");
        Department department = id == null ? new Department() : findDepartment(id);
        departments.findByName(name).filter(other -> !other.getId().equals(id)).ifPresent(other -> {
            throw UiInput.invalid("name", "The name has already been taken.");
        });
        department.setName(name);
        department.setDescription(description);
        department.setActive(input.bool("is_active", true));
        departments.save(department);
    }

    /** Deletes the department; its tickets and agents are left without one. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void deleteDepartment(Long id) {
        Department department = findDepartment(id);
        for (Ticket ticket : tickets.findAll(inDepartment(id))) {
            ticket.setDepartment(null);
        }
        department.getAgents().forEach(agent -> agent.setDepartment(null));
        departments.delete(department);
        departments.flush();
    }

    // ── Tags ────────────────────────────────────────────────────────────

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Map<String, Object> tags() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Tag tag : tags.findAll()) {
            Map<String, Object> row = UiPresenter.tag(tag);
            row.put("tickets_count", tickets.count(taggedWith(tag.getId())));
            rows.add(row);
        }
        rows.sort(Comparator.comparing(row -> String.valueOf(row.get("name"))));
        return Map.of("tags", rows);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void saveTag(Long id, UiInput input) {
        String name = input.requiredString("name", 255);
        String color = input.string("color");
        if (color != null && !HEX_COLOR.matcher(color).matches()) {
            throw UiInput.invalid("color", "The color field format is invalid.");
        }
        Tag tag = id == null ? new Tag() : findTag(id);
        tags.findByName(name).filter(other -> !other.getId().equals(id)).ifPresent(other -> {
            throw UiInput.invalid("name", "The name has already been taken.");
        });
        tag.setName(name);
        tag.setColor(color);
        tags.save(tag);
    }

    /** Deletes the tag and takes it off every ticket that has it. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void deleteTag(Long id) {
        Tag tag = findTag(id);
        for (Ticket ticket : tickets.findAll(taggedWith(id))) {
            ticket.getTags().removeIf(given -> id.equals(given.getId()));
        }
        tickets.flush();
        tags.delete(tag);
        tags.flush();
    }

    private static Map<String, Object> department(Department department) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", department.getId());
        map.put("name", department.getName());
        map.put("description", department.getDescription());
        map.put("is_active", department.isActive());
        return map;
    }

    private Department findDepartment(Long id) {
        return departments.findById(id).orElseThrow(() -> new EntityNotFoundException("Department not found"));
    }

    private Tag findTag(Long id) {
        return tags.findById(id).orElseThrow(() -> new EntityNotFoundException("Tag not found"));
    }

    private boolean bool(String key, boolean fallback) {
        return settings.get(key).map(v -> "1".equals(v) || "true".equalsIgnoreCase(v)).orElse(fallback);
    }
}
