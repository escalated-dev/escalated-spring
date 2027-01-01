package dev.escalated.security;

import static dev.escalated.security.AccessTestSupport.staff;
import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Department;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.models.Workflow;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.repositories.WorkflowRepository;
import dev.escalated.services.DataRetentionService;
import dev.escalated.services.SettingsService;
import dev.escalated.services.TicketService;
import dev.escalated.services.WorkflowAdminService;
import hostapp.HostApplication;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

/**
 * SQL written by hand finds the tables in {@code hibernate.default_schema} when that schema is not on
 * the connection's search path. On an H2 database of its own, as {@link TwoFactorSchemaTest}.
 */
class TablesInAnotherSchemaTest {

    private static ConfigurableApplicationContext app;

    @BeforeAll
    static void start() {
        app = new SpringApplicationBuilder(HostApplication.class).profiles("test").run(
                "--server.port=0",
                "--spring.mail.host=localhost",
                "--spring.datasource.url=jdbc:h2:mem:tables_in_another_schema;DB_CLOSE_DELAY=-1",
                "--spring.datasource.driver-class-name=org.h2.Driver",
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "--spring.jpa.properties.hibernate.default_schema=support_desk",
                "--spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
                "--escalated.visibility=department");
    }

    @AfterAll
    static void stop() {
        if (app != null) {
            app.close();
        }
    }

    private static Ticket ticket(Department department) {
        return app.getBean(TicketService.class).create("Request", "body", "Customer", "customer@example.test",
                TicketPriority.MEDIUM, department.getId());
    }

    private static Department department(String name) {
        Department department = new Department();
        department.setName(name);
        return app.getBean(DepartmentRepository.class).save(department);
    }

    @Test
    void anAgentSeesTheTicketsOfTheirDepartmentOnly() {
        AgentProfile agent = staff(app.getBean(AgentProfileRepository.class), "agent", false, null);
        agent.setDepartment(department("Support"));
        agent = app.getBean(AgentProfileRepository.class).save(agent);
        Ticket visible = ticket(agent.getDepartment());
        Ticket hidden = ticket(department("Delivery"));
        Authentication actor = new UsernamePasswordAuthenticationToken(agent.getEmail(), "", List.of());
        TicketAccess access = app.getBean(TicketAccess.class);
        TicketRepository tickets = app.getBean(TicketRepository.class);

        List<Ticket> listed = access.runAs(actor, () -> tickets.findAll());
        assertThat(listed).extracting(Ticket::getId).containsExactly(visible.getId());
        Optional<Ticket> other = access.runAs(actor, () -> tickets.findById(hidden.getId()));
        assertThat(other).isEmpty();
        // A write asks for the stored ticket in SQL of its own.
        access.runAs(actor, () -> app.getBean(TicketService.class)
                .addReply(visible.getId(), "Hello", "Agent", "agent@example.test", "agent", false));

        try (EntityManager manager = app.getBean(EntityManagerFactory.class).createEntityManager()) {
            for (String entity : TicketAccessSql.TABLES.keySet()) {
                access.runAs(actor, () -> manager.createQuery("select e from " + entity + " e").getResultList());
            }
            manager.clear();
            List<Ticket> answered = access.runAs(actor, () -> manager.createQuery(
                    "select t from Ticket t join fetch t.replies", Ticket.class).getResultList());
            assertThat(answered).extracting(Ticket::getId).containsExactly(visible.getId());
        }
    }

    @Test
    void retentionPurgesTheRows() {
        app.getBean(SettingsService.class).set("retention_closed_tickets", "5_years", "data_retention");
        Ticket expired = ticket(department("Archive"));
        expired.setStatus(TicketStatus.CLOSED);
        expired.setClosedAt(Instant.now().minus(Duration.ofDays(6 * 365)));
        app.getBean(TicketRepository.class).save(expired);
        DataRetentionService retention = app.getBean(DataRetentionService.class);

        assertThat(retention.preview(Instant.now()).tickets()).isEqualTo(1);
        assertThat(retention.purgeExpired(false, Instant.now()).closedTickets()).isEqualTo(1);
        assertThat(app.getBean(TicketRepository.class).findById(expired.getId())).isEmpty();
    }

    @Test
    void aWorkflowCanBeDeleted() {
        Workflow workflow = new Workflow();
        workflow.setName("Route");
        workflow.setTriggerEvent("ticket.updated");
        workflow.setConditions("{}");
        workflow.setActions("[]");
        WorkflowRepository workflows = app.getBean(WorkflowRepository.class);
        Long id = workflows.save(workflow).getId();

        app.getBean(WorkflowAdminService.class).delete(id);

        assertThat(workflows.findById(id)).isEmpty();
    }
}
