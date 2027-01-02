package dev.escalated.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Automation;
import dev.escalated.models.ChatRoutingRule;
import dev.escalated.models.ChatSession;
import dev.escalated.models.DeferredWorkflowJob;
import dev.escalated.models.Department;
import dev.escalated.models.EscalationRule;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.DeferredWorkflowJobRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.scheduling.SlaScheduler;
import dev.escalated.services.AutomationRunner;
import dev.escalated.services.ChatRoutingService;
import dev.escalated.services.ChatSessionService;
import dev.escalated.services.TicketService;
import dev.escalated.services.WorkflowExecutorService;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Tickets and chats go only to active staff, also while ticket visibility is not limited. */
@SpringBootTest(classes = hostapp.HostApplication.class)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.mail.host=localhost")
@Transactional
class AssigneeEligibilityTest {

    @Autowired TicketAccess access;
    @Autowired TicketService service;
    @Autowired TicketRepository tickets;
    @Autowired AgentProfileRepository agents;
    @Autowired DepartmentRepository departments;
    @Autowired DeferredWorkflowJobRepository jobs;
    @Autowired WorkflowExecutorService workflows;
    @Autowired AutomationRunner automations;
    @Autowired SlaScheduler escalations;
    @Autowired ChatRoutingService routing;
    @Autowired ChatSessionService chats;
    @Autowired EntityManager manager;

    private AgentProfile profile(boolean active, boolean agent, boolean admin) {
        AgentProfile profile = AccessTestSupport.staff(agents, "assignee", admin, null);
        profile.setActive(active);
        profile.setAgent(agent);
        return agents.saveAndFlush(profile);
    }

    private Ticket ticket() {
        return service.create("Request", "body", "Customer", "customer@example.test", TicketPriority.MEDIUM, null);
    }

    @ParameterizedTest
    @CsvSource({"true,true,false,true", "true,false,true,true", "false,true,false,false", "false,false,true,false",
        "true,false,false,false"})
    void onlyActiveStaffCanBeAssigned(boolean active, boolean agent, boolean admin, boolean expected) {
        assertThat(access.enabled()).isFalse();
        assertThat(access.canAssign(ticket(), profile(active, agent, admin))).isEqualTo(expected);
    }

    @Test
    void anAgentDeactivatedSinceTheyWereLoadedIsRefused() {
        AgentProfile loaded = profile(true, true, false);
        Ticket ticket = ticket();
        manager.flush();
        manager.createQuery("update AgentProfile a set a.active = false where a.id = :id")
                .setParameter("id", loaded.getId()).executeUpdate();
        assertThat(loaded.isActive()).isTrue();

        assertThat(access.canAssign(ticket, loaded)).isFalse();
    }

    /** Without a transaction around it, as the schedulers run the rules: what is read back was committed. */
    @ParameterizedTest
    @CsvSource({"workflow,true", "workflow,false", "automation,true", "automation,false", "escalation,true",
        "escalation,false"})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aStoredRuleAssignsOnlyToActiveStaffAndItsOtherStepsStillRun(String engine, boolean active) {
        AgentProfile named = profile(active, true, false);
        Ticket ticket = ticket();
        String type = switch (engine) {
            case "workflow" -> "assign_agent";
            case "automation" -> "assign";
            default -> "assign_to";
        };
        String actions = "[{\"type\":\"" + type + "\",\"value\":\"" + named.getId() + "\"},"
                + "{\"type\":\"change_priority\",\"value\":\"urgent\"}]";
        switch (engine) {
            case "workflow" -> workflows.execute(ticket, actions);
            case "automation" -> {
                Automation automation = new Automation();
                automation.setId(1L);
                automation.setName("Assign");
                List<Map<String, Object>> steps = List.of(Map.of("type", type, "value", named.getId()),
                        Map.of("type", "change_priority", "value", "urgent"));
                ReflectionTestUtils.invokeMethod(automations, "execute", automation, steps, ticket);
            }
            default -> {
                EscalationRule rule = new EscalationRule();
                rule.setName("Assign");
                rule.setActions(actions);
                ReflectionTestUtils.invokeMethod(escalations, "applyEscalationRule", ticket, rule);
            }
        }

        Ticket saved = tickets.findById(ticket.getId()).orElseThrow();
        assertThat(saved.getAssignedAgent() == null ? null : saved.getAssignedAgent().getId())
                .isEqualTo(active ? named.getId() : null);
        assertThat(saved.getPriority()).isEqualTo(TicketPriority.URGENT);
        tickets.deleteById(ticket.getId());
        agents.deleteById(named.getId());
    }

    /** The job runs without a transaction around it, as on its schedule: the ticket is detached. */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aDeferredDepartmentChangeChecksTheAssigneeOfTheTicket(boolean active) {
        AgentProfile assignee = profile(active, true, false);
        Department department = new Department();
        department.setName("Moved");
        departments.save(department);
        Ticket ticket = new Ticket();
        ticket.setSubject("Request");
        ticket.setBody("body");
        ticket.setTicketNumber("MOVE-" + assignee.getId());
        ticket.setRequesterName("Customer");
        ticket.setRequesterEmail("customer@example.test");
        ticket.setAssignedAgent(assignee);
        tickets.save(ticket);
        DeferredWorkflowJob job = new DeferredWorkflowJob();
        job.setTicketId(ticket.getId());
        job.setRemainingActionsJson("[{\"type\":\"set_department\",\"value\":\"" + department.getId() + "\"}]");
        job.setRunAt(Instant.now().minusSeconds(1));
        job.setStatus("pending");
        jobs.save(job);
        try {
            workflows.runDueDeferredJobs();

            Ticket saved = tickets.findById(ticket.getId()).orElseThrow();
            assertThat(saved.getDepartment()).isNotNull();
            assertThat(saved.getDepartment().getId()).isEqualTo(department.getId());
            assertThat(saved.getAssignedAgent() != null).isEqualTo(active);
        } finally {
            jobs.deleteById(job.getId());
            tickets.deleteById(ticket.getId());
            departments.deleteById(department.getId());
            agents.deleteById(assignee.getId());
        }
    }

    @Test
    void aChatRoutedToAnAgentWhoIsNotActiveWaitsInTheQueue() {
        ChatRoutingRule rule = routing.createRule("Route", null, profile(false, true, false).getId(), null, -1);
        assertThat(routing.resolve(null).agentId()).isEqualTo(rule.getAgentId());

        ChatSession chat = chats.start("Visitor", "visitor@example.test", "Hello", null);

        assertThat(chat.getStatus()).isEqualTo("waiting");
        assertThat(chat.getAgentId()).isNull();
        assertThat(tickets.findById(chat.getTicketId()).orElseThrow().getAssignedAgent()).isNull();
    }
}
