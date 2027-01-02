package dev.escalated.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.AgentSkill;
import dev.escalated.models.Automation;
import dev.escalated.models.ChatRoutingRule;
import dev.escalated.models.ChatSession;
import dev.escalated.models.DeferredWorkflowJob;
import dev.escalated.models.Department;
import dev.escalated.models.EscalationRule;
import dev.escalated.models.Skill;
import dev.escalated.models.SkillRoutingDepartment;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.DeferredWorkflowJobRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.scheduling.SlaScheduler;
import dev.escalated.services.AgentService;
import dev.escalated.services.AutomationRunner;
import dev.escalated.services.ChatRoutingService;
import dev.escalated.services.ChatSessionService;
import dev.escalated.services.SkillRoutingService;
import dev.escalated.services.TicketService;
import dev.escalated.services.UserService;
import dev.escalated.services.WorkflowExecutorService;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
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
    @Autowired UserService users;
    @Autowired AgentService agentService;
    @Autowired SkillRoutingService skillRouting;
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

    /** A host may give somebody a role and a ticket in one transaction. */
    @ParameterizedTest
    @CsvSource({"ticket,true", "ticket,false", "workflow,true", "workflow,false"})
    void aRoleChangedEarlierInTheTransactionCounts(String by, boolean granted) {
        AgentProfile person = profile(true, !granted, false);
        Ticket ticket = ticket();
        manager.flush();
        users.updateRole(person.getId(), "agent", granted, null);

        if ("workflow".equals(by)) {
            workflows.execute(ticket, "[{\"type\":\"assign_agent\",\"value\":\"" + person.getId() + "\"}]");
        } else if (granted) {
            service.assign(ticket.getId(), person.getId(), "host@example.test");
        } else {
            assertThatThrownBy(() -> service.assign(ticket.getId(), person.getId(), "host@example.test"))
                    .isInstanceOf(AccessDeniedException.class);
        }

        assertThat(tickets.findById(ticket.getId()).orElseThrow().getAssignedAgent()).isEqualTo(granted ? person : null);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aRoleChangedEarlierInTheTransactionCountsForAChatTransfer(boolean granted) {
        AgentProfile person = profile(true, !granted, false);
        Department department = department("Transfer");
        ChatSession chat = chats.start("Visitor", "visitor@example.test", "Hello", null);
        manager.flush();
        users.updateRole(person.getId(), "agent", granted, null);

        if (granted) {
            chats.transfer(chat.getId(), person.getId(), department.getId());
        } else {
            assertThatThrownBy(() -> chats.transfer(chat.getId(), person.getId(), department.getId()))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        Ticket moved = tickets.findById(chat.getTicketId()).orElseThrow();
        assertThat(moved.getAssignedAgent()).isEqualTo(granted ? person : null);
        assertThat(moved.getDepartment()).isEqualTo(granted ? department : null);
    }

    /** A demoted agent cannot take a new chat: it waits, and starting it does not fail. */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void aRoleChangedEarlierInTheTransactionCountsForANewChat(boolean granted) {
        AgentProfile person = profile(true, !granted, false);
        routing.createRule("Route", null, person.getId(), null, -1);
        manager.flush();
        users.updateRole(person.getId(), "agent", granted, null);

        ChatSession chat = chats.start("Visitor", "visitor@example.test", "Hello", null);

        assertThat(chat.getStatus()).isEqualTo(granted ? "active" : "waiting");
        assertThat(chat.getAgentId()).isEqualTo(granted ? person.getId() : null);
        assertThat(tickets.findById(chat.getTicketId()).orElseThrow().getAssignedAgent())
                .isEqualTo(granted ? person : null);
    }

    @Test
    void aProfileAddedOrRemovedEarlierInTheTransactionCounts() {
        Ticket ticket = ticket();
        AgentProfile added = AccessTestSupport.staff(agents, "added", false, null);
        added.setAgent(false);
        assertThat(access.canAssign(ticket, added)).isFalse();
        added.setAgent(true);
        assertThat(access.canAssign(ticket, added)).isTrue();

        manager.flush();
        manager.remove(added);
        assertThat(access.canAssign(ticket, added)).isFalse();
    }

    /** What this transaction did not change is read from the database. */
    @Test
    void aPendingChangeDoesNotHideWhatOthersChanged() {
        AgentProfile loaded = profile(true, false, false);
        Ticket ticket = ticket();
        manager.flush();
        manager.createQuery("update AgentProfile a set a.active = false where a.id = :id")
                .setParameter("id", loaded.getId()).executeUpdate();
        loaded.setAgent(true);

        assertThat(access.canAssign(ticket, loaded)).isFalse();
    }

    /** A department change keeps the assignee only while they are staff. */
    @ParameterizedTest
    @CsvSource({"ticket,true", "ticket,false", "workflow,true", "workflow,false"})
    void aRoleChangedEarlierInTheTransactionCountsForADepartmentChange(String by, boolean granted) {
        AgentProfile person = profile(true, true, false);
        Department department = department("Move");
        Ticket ticket = ticket();
        ticket.setAssignedAgent(person);
        if (granted) {
            person.setAgent(false);
        }
        manager.flush();
        users.updateRole(person.getId(), "agent", granted, null);

        if ("workflow".equals(by)) {
            workflows.execute(ticket, "[{\"type\":\"set_department\",\"value\":\"" + department.getId() + "\"}]");
        } else {
            service.changeDepartment(ticket.getId(), department.getId(), "host@example.test");
        }

        Ticket moved = tickets.findById(ticket.getId()).orElseThrow();
        assertThat(moved.getDepartment()).isEqualTo(department);
        assertThat(moved.getAssignedAgent()).isEqualTo(granted ? person : null);
    }

    private Department department(String name) {
        Department department = new Department();
        department.setName(name);
        return departments.save(department);
    }

    /** While visibility is not limited, more candidates to choose from mean no more queries. */
    @Test
    void choosingAnAgentDoesNotReadEveryCandidateAgain() {
        Department department = new Department();
        department.setName("Counted");
        departments.save(department);
        Skill skill = new Skill();
        skill.setName("Counted");
        skill.setSlug("counted");
        manager.persist(skill);
        SkillRoutingDepartment mapping = new SkillRoutingDepartment();
        mapping.setSkill(skill);
        mapping.setDepartment(department);
        manager.persist(mapping);
        Ticket ticket = ticket();
        ticket.setDepartment(department);

        candidate(department, skill);
        long agentOfOne = queries(() -> assertThat(agentService.findBestAvailableAgentForTicket(ticket, null)).isPresent());
        long skillOfOne = queries(() -> assertThat(skillRouting.findMatchingAgents(ticket)).hasSize(1));
        candidate(department, skill);
        candidate(department, skill);

        assertThat(queries(() -> assertThat(agentService.findBestAvailableAgentForTicket(ticket, null)).isPresent()))
                .isEqualTo(agentOfOne);
        assertThat(queries(() -> assertThat(skillRouting.findMatchingAgents(ticket)).hasSize(3))).isEqualTo(skillOfOne);
    }

    private void candidate(Department department, Skill skill) {
        AgentProfile candidate = profile(true, true, false);
        candidate.setAvailable(true);
        candidate.setDepartment(department);
        AgentSkill held = new AgentSkill();
        held.setUserId(candidate.getId());
        held.setSkill(skill);
        manager.persist(held);
    }

    /** The statements {@code work} runs on this thread; schedulers and listeners run on others. */
    private long queries(Runnable work) {
        manager.flush();
        Logger sql = (Logger) LoggerFactory.getLogger("org.hibernate.SQL");
        Level level = sql.getLevel();
        String thread = Thread.currentThread().getName();
        AtomicLong statements = new AtomicLong();
        AppenderBase<ILoggingEvent> counter = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (thread.equals(event.getThreadName())) {
                    statements.incrementAndGet();
                }
            }
        };
        counter.start();
        sql.addAppender(counter);
        sql.setLevel(Level.DEBUG);
        try {
            work.run();
        } finally {
            sql.setLevel(level);
            sql.detachAppender(counter);
        }
        assertThat(statements.get()).isPositive();
        return statements.get();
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
