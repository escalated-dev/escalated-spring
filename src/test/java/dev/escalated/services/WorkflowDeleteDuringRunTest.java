package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;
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
 * A workflow deleted while a run is writing its log. Workflows run on another thread after the
 * change that fired them ({@link WorkflowListener}), so an admin can delete a workflow while a run
 * has inserted a log row for it and not yet committed. The delete must wait for that run and
 * remove its log too, rather than fail on the log's foreign key: a schema Hibernate built has no
 * {@code ON DELETE CASCADE}.
 *
 * <p>Row locks are what this is about, so it runs on the PostgreSQL and MySQL legs.
 */
@SpringBootTest(classes = HostApplication.class)
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.mail.host=localhost")
class WorkflowDeleteDuringRunTest {

    @Autowired private WorkflowAdminService admin;
    @Autowired private WorkflowRepository workflows;
    @Autowired private WorkflowLogRepository logs;
    @Autowired private TicketService ticketService;
    @Autowired private TicketRepository tickets;

    @Autowired
    @Qualifier(EscalatedTransactionManagers.ESCALATED)
    private PlatformTransactionManager transactionManager;

    private Workflow workflow;
    private Ticket ticket;

    @AfterEach
    void cleanUp() {
        if (workflow != null && workflows.existsById(workflow.getId())) {
            admin.delete(workflow.getId());
        }
        if (ticket != null) {
            tickets.findById(ticket.getId()).ifPresent(tickets::delete);
        }
    }

    @Test
    void aDeleteWaitsForARunWritingItsLogAndRemovesThatLog() throws Exception {
        assumeTrue(Set.of("postgres", "mysql").contains(System.getProperty("escalated.test.database", "h2")),
                "row locking is checked on PostgreSQL and MySQL");
        String unique = UUID.randomUUID().toString().substring(0, 8);
        Workflow wf = new Workflow();
        wf.setName("Deleted mid-run " + unique);
        // A trigger nothing fires, so only this test's run writes a log for it.
        wf.setTriggerEvent("ticket.deleted_mid_run_" + unique);
        wf.setConditions("{\"all\":[]}");
        wf.setActions("[]");
        workflow = workflows.save(wf);
        ticket = ticketService.create("Run " + unique, "Body", "Customer", "customer-" + unique + "@example.com",
                TicketPriority.LOW, null);

        CountDownLatch logWritten = new CountDownLatch(1);
        CountDownLatch commitRun = new CountDownLatch(1);
        CompletableFuture<Void> run = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    WorkflowLog log = new WorkflowLog();
                    log.setWorkflow(workflows.getReferenceById(workflow.getId()));
                    log.setTicket(tickets.getReferenceById(ticket.getId()));
                    log.setTriggerEvent(workflow.getTriggerEvent());
                    log.setConditionsMatched(false);
                    logs.saveAndFlush(log);
                    logWritten.countDown();
                    try {
                        commitRun.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
        assertThat(logWritten.await(20, TimeUnit.SECONDS)).isTrue();

        CompletableFuture<Void> delete = CompletableFuture.runAsync(() -> admin.delete(workflow.getId()));
        // Give the delete time to reach the run's lock before the run commits.
        Thread.sleep(1000);
        commitRun.countDown();
        run.get(20, TimeUnit.SECONDS);
        delete.get(20, TimeUnit.SECONDS);

        assertThat(workflows.existsById(workflow.getId())).isFalse();
        List<WorkflowLog> left = logs.findRecentForWorkflow(workflow.getId(), PageRequest.of(0, 10));
        assertThat(left).isEmpty();
    }
}
