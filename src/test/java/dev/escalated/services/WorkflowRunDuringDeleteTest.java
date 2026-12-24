package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.Workflow;
import dev.escalated.models.WorkflowLog;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.repositories.WorkflowLogRepository;
import dev.escalated.repositories.WorkflowRepository;
import hostapp.HostApplication;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A workflow deleted while a run that already read the workflow list is still going. Workflows run
 * on another thread after the change that fired them ({@link WorkflowListener}), all of one event's
 * workflows in one transaction. When an admin deletes one of them after the run read the list but
 * before it reached that workflow, the run must skip it and keep what the other workflows did,
 * rather than fail on the log's foreign key and roll back the whole run.
 *
 * <p>Row locks are what this is about, so it runs on the PostgreSQL and MySQL legs.
 */
@SpringBootTest(classes = HostApplication.class)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.mail.host=localhost")
class WorkflowRunDuringDeleteTest {

    @Autowired private WorkflowRunnerService runner;
    @Autowired private WorkflowAdminService admin;
    @Autowired private WorkflowRepository workflows;
    @Autowired private WorkflowLogRepository logs;
    @Autowired private TicketService ticketService;
    @Autowired private TicketRepository tickets;

    @Autowired
    @Qualifier(EscalatedTransactionManagers.ESCALATED)
    private PlatformTransactionManager transactionManager;

    private Workflow kept;
    private Workflow deleted;
    private Ticket ticket;

    @AfterEach
    void cleanUp() {
        for (Workflow wf : new Workflow[] {kept, deleted}) {
            if (wf != null && workflows.existsById(wf.getId())) {
                admin.delete(wf.getId());
            }
        }
        if (ticket != null) {
            tickets.findById(ticket.getId()).ifPresent(tickets::delete);
        }
    }

    @Test
    void aWorkflowDeletedMidRunIsSkippedAndTheOthersAreKept() throws Exception {
        assumeTrue(Set.of("postgres", "mysql").contains(System.getProperty("escalated.test.database", "h2")),
                "row locking is checked on PostgreSQL and MySQL");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        // A trigger nothing else fires, so only this test runs these workflows.
        String trigger = "ticket.run_during_delete_" + unique;
        kept = workflows.save(workflow("Kept " + unique, trigger, 1,
                "[{\"type\":\"change_priority\",\"value\":\"urgent\"}]"));
        deleted = workflows.save(workflow("Deleted " + unique, trigger, 2, "[]"));
        ticket = ticketService.create("Run " + unique, "Body", "Customer", "customer-" + unique + "@example.com",
                TicketPriority.LOW, null);

        // Hold the first workflow's row so the run stops there, after it has read the list.
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    workflows.lockById(kept.getId());
                    held.countDown();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> runner.runForEvent(trigger, ticket.getId()));
        // Give the run time to read the list and reach the held row.
        Thread.sleep(1000);
        admin.delete(deleted.getId());
        release.countDown();
        holder.get(20, TimeUnit.SECONDS);

        assertThatCode(() -> run.get(20, TimeUnit.SECONDS)).doesNotThrowAnyException();
        assertThat(tickets.findById(ticket.getId()).orElseThrow().getPriority()).isEqualTo(TicketPriority.URGENT);
        List<WorkflowLog> keptLogs = logs.findRecentForWorkflow(kept.getId(), PageRequest.of(0, 10));
        assertThat(keptLogs).hasSize(1);
        assertThat(keptLogs.get(0).isConditionsMatched()).isTrue();
        assertThat(workflows.existsById(deleted.getId())).isFalse();
        assertThat(logs.findRecentForWorkflow(deleted.getId(), PageRequest.of(0, 10))).isEmpty();
    }

    private static Workflow workflow(String name, String trigger, int position, String actions) {
        Workflow wf = new Workflow();
        wf.setName(name);
        wf.setTriggerEvent(trigger);
        wf.setPosition(position);
        wf.setConditions("{\"all\":[]}");
        wf.setActions(actions);
        return wf;
    }
}
