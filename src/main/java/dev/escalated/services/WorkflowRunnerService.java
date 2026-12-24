package dev.escalated.services;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.events.EventNames;
import dev.escalated.models.Ticket;
import dev.escalated.models.Workflow;
import dev.escalated.models.WorkflowLog;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.repositories.WorkflowLogRepository;
import dev.escalated.repositories.WorkflowRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Orchestrates evaluation + execution of Workflows for a given trigger
 * event.
 *
 * <p>For each active Workflow matching the trigger (in {@code position}
 * order), evaluates conditions via {@link WorkflowEngine} and, if matched,
 * dispatches to {@link WorkflowExecutorService}. Writes a
 * {@link WorkflowLog} row per Workflow considered. Honors
 * {@code stop_on_match}.
 *
 * <p>Executor errors are caught so one misbehaving workflow never blocks
 * the rest — the failure is stamped on its log row via {@code errorMessage}.
 *
 * <p>Mirrors the NestJS reference {@code workflow-runner.service.ts}.
 */
@Service
public class WorkflowRunnerService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowRunnerService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WorkflowRepository workflowRepository;
    private final WorkflowLogRepository workflowLogRepository;
    private final WorkflowEngine engine;
    private final WorkflowExecutorService executor;
    private final TicketRepository ticketRepository;

    public WorkflowRunnerService(
            WorkflowRepository workflowRepository,
            WorkflowLogRepository workflowLogRepository,
            WorkflowEngine engine,
            WorkflowExecutorService executor,
            TicketRepository ticketRepository) {
        this.workflowRepository = workflowRepository;
        this.workflowLogRepository = workflowLogRepository;
        this.engine = engine;
        this.executor = executor;
        this.ticketRepository = ticketRepository;
    }

    /**
     * Runs the workflows for {@code triggerEvent} against the ticket with this
     * id, loaded afresh in a transaction of its own.
     *
     * <p>For callers on a different thread from the change that raised the
     * event, whose ticket instance belongs to a persistence context that has
     * closed: actions such as {@code add_tag} walk the ticket's lazy
     * associations, and a closed context cannot load them.
     */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public void runForEvent(String triggerEvent, Long ticketId) {
        ticketRepository
                .findById(ticketId)
                .ifPresentOrElse(
                        ticket -> runForEvent(triggerEvent, ticket),
                        () ->
                                log.warn(
                                        "[WorkflowRunner] {} skipped: ticket #{} no longer exists",
                                        triggerEvent,
                                        ticketId));
    }

    /**
     * Load active workflows for the trigger event, evaluate conditions,
     * execute actions on the matches, and write audit logs.
     *
     * @param triggerEvent the event name, e.g. {@code "ticket.created"}
     * @param ticket       the ticket being acted on
     */
    public void runForEvent(String triggerEvent, Ticket ticket) {
        List<Workflow> workflows = activeWorkflowsFor(triggerEvent);
        if (workflows.isEmpty()) {
            return;
        }

        Map<String, String> conditionMap = ticketToConditionMap(ticket);

        for (Workflow wf : workflows) {
            if (deletedSinceRead(wf)) {
                log.info("[WorkflowRunner] workflow #{} ({}) skipped on ticket #{}: deleted during the run",
                        wf.getId(), wf.getName(), ticket.getId());
                continue;
            }
            Instant startedAt = Instant.now();
            boolean matched = evaluate(wf, conditionMap);

            WorkflowLog logRow = new WorkflowLog();
            logRow.setWorkflow(wf);
            logRow.setTicket(ticket);
            logRow.setTriggerEvent(triggerEvent);
            logRow.setConditionsMatched(matched);
            logRow.setStartedAt(startedAt);
            logRow = workflowLogRepository.save(logRow);

            if (!matched) {
                continue;
            }

            try {
                List<Map<String, Object>> executed = executor.execute(ticket, wf.getActions());
                logRow.setActionsExecutedJson(safeSerialize(executed));
                logRow.setCompletedAt(Instant.now());
                workflowLogRepository.save(logRow);
            } catch (RuntimeException ex) {
                log.error("Workflow #{} ({}) failed on ticket #{}: {}",
                        wf.getId(), wf.getName(), ticket.getId(), ex.getMessage());
                logRow.setErrorMessage(ex.getMessage());
                logRow.setCompletedAt(Instant.now());
                workflowLogRepository.save(logRow);
            }

            if (wf.isStopOnMatch()) {
                break;
            }
        }
    }

    /**
     * Whether an admin deleted this workflow after the run read the list. All of an event's
     * workflows run in one transaction, so writing a log for a deleted workflow would fail on the
     * log's foreign key and roll back what the other workflows did. The workflow is read again
     * under a share lock held until the run commits: a delete in progress is waited for (it locks
     * the row first, see {@link WorkflowAdminService#delete}), and a later one waits for the run.
     * Outside a transaction there is nothing to roll back and no lock to hold, so nothing is read.
     */
    private boolean deletedSinceRead(Workflow wf) {
        if (wf.getId() == null || !TransactionSynchronizationManager.isActualTransactionActive()) {
            return false;
        }
        return workflowRepository.lockForRun(wf.getId()).isEmpty();
    }

    /**
     * The active workflows for an event, in position order, including those
     * saved under a legacy name for it (e.g. {@code ticket.replied} for
     * {@code reply.created}).
     */
    private List<Workflow> activeWorkflowsFor(String triggerEvent) {
        List<String> names = EventNames.aliasesOf(triggerEvent);
        if (names.size() == 1) {
            return workflowRepository.findByTriggerEventAndIsActiveTrueOrderByPositionAsc(names.get(0));
        }
        List<Workflow> merged = new ArrayList<>();
        for (String name : names) {
            for (Workflow wf : workflowRepository.findByTriggerEventAndIsActiveTrueOrderByPositionAsc(name)) {
                boolean seen = merged.stream().anyMatch(existing -> existing == wf
                        || (existing.getId() != null && existing.getId().equals(wf.getId())));
                if (!seen) {
                    merged.add(wf);
                }
            }
        }
        merged.sort(Comparator.comparingInt(Workflow::getPosition));
        return merged;
    }

    /**
     * Parse the workflow's {@code conditions} JSON and evaluate it
     * against the ticket field-map. A null/blank conditions payload
     * matches everything (same rule as NestJS).
     */
    private boolean evaluate(Workflow wf, Map<String, String> conditionMap) {
        String conditionsJson = wf.getConditions();
        if (conditionsJson == null || conditionsJson.isBlank()) {
            return true;
        }
        try {
            Map<String, Object> conditions =
                    WorkflowEngine.normalizeConditions(MAPPER.readValue(conditionsJson, Object.class));
            if (conditions == null) {
                log.warn("[WorkflowRunner] unreadable conditions on workflow #{}", wf.getId());
                return false;
            }
            return engine.evaluateConditions(conditions, conditionMap);
        } catch (Exception ex) {
            log.warn("[WorkflowRunner] bad conditions JSON on workflow #{}: {}",
                    wf.getId(), ex.getMessage());
            return false;
        }
    }

    private static String safeSerialize(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Flattens a ticket into a string-keyed, string-valued map for the condition evaluator (which
     * treats all fields as strings). Relations and objects are skipped.
     */
    public static Map<String, String> ticketToConditionMap(Ticket ticket) {
        Map<String, String> map = new HashMap<>();
        put(map, "id", ticket.getId());
        put(map, "subject", ticket.getSubject());
        put(map, "body", ticket.getBody());
        put(map, "ticket_type", ticket.getTicketType());
        put(map, "account_type", ticket.getAccountType());
        put(map, "account_id", ticket.getAccountId());
        put(map, "ticket_number", ticket.getTicketNumber());
        put(map, "requester_name", ticket.getRequesterName());
        put(map, "requester_email", ticket.getRequesterEmail());
        if (ticket.getPriority() != null) {
            map.put("priority", ticket.getPriority().name().toLowerCase());
        }
        if (ticket.getStatus() != null) {
            map.put("status", ticket.getStatus().name().toLowerCase());
        }
        if (ticket.getDepartment() != null && ticket.getDepartment().getId() != null) {
            map.put("department_id", String.valueOf(ticket.getDepartment().getId()));
        }
        if (ticket.getAssignedAgent() != null && ticket.getAssignedAgent().getId() != null) {
            map.put("assigned_agent_id", String.valueOf(ticket.getAssignedAgent().getId()));
            map.put("assigned_to", String.valueOf(ticket.getAssignedAgent().getId()));
        }
        put(map, "channel", ticket.getChannel());
        put(map, "description", ticket.getBody());
        Instant now = Instant.now();
        if (ticket.getCreatedAt() != null) {
            map.put("hours_since_created", hoursBetween(ticket.getCreatedAt(), now));
        }
        if (ticket.getUpdatedAt() != null) {
            map.put("hours_since_updated", hoursBetween(ticket.getUpdatedAt(), now));
        }
        try {
            if (ticket.getTags() != null) {
                map.put("tags", ticket.getTags().stream()
                        .map(dev.escalated.models.Tag::getName)
                        .filter(java.util.Objects::nonNull)
                        .sorted()
                        .collect(java.util.stream.Collectors.joining(",")));
            }
        } catch (RuntimeException detached) {
            // A ticket handed over outside a persistence context cannot load
            // its tags; tag conditions then see none.
        }
        return map;
    }

    private static String hoursBetween(Instant from, Instant to) {
        return String.valueOf(java.time.Duration.between(from, to).toSeconds() / 3600.0);
    }

    private static void put(Map<String, String> map, String key, Object value) {
        if (value != null) {
            map.put(key, String.valueOf(value));
        }
    }
}
