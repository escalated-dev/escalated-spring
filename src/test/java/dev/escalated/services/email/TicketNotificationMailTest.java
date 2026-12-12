package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketFollower;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.TicketFollowerRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.EmailServiceTicketNotificationTest;
import dev.escalated.services.SettingsService;
import dev.escalated.services.TicketService;
import hostapp.HostApplication;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Ticket notification email end to end: the real services raise the events, the listener hands
 * them on after commit, and the notifier sends through the (mocked) mail sender on another
 * thread. Recipients follow escalated-laravel.
 */
@SpringBootTest(classes = HostApplication.class)
@ActiveProfiles("test")
@TestPropertySource(properties = {
    "spring.mail.host=localhost",
    "escalated.ui.enabled=true",
    "escalated.email.domain=support.example.com",
    "escalated.email.inbound-secret=notification-test-secret",
    "escalated.email.app-url=https://support.example.com/",
})
class TicketNotificationMailTest {

    private static final Duration PATIENCE = Duration.ofSeconds(10);
    private static final Duration SETTLE = Duration.ofMillis(400);

    @Autowired private TicketService ticketService;
    @Autowired private TicketRepository tickets;
    @Autowired private AgentProfileRepository agents;
    @Autowired private TicketFollowerRepository followers;
    @Autowired private SettingsService settings;
    @Autowired private TicketMailSettings switches;

    @MockitoBean private JavaMailSender mailSender;

    private final List<MimeMessage> outbox = new CopyOnWriteArrayList<>();
    private final List<Long> createdTickets = new ArrayList<>();
    private final List<Long> createdAgents = new ArrayList<>();
    private String unique;
    private String requester;
    private AgentProfile admin;
    private AgentProfile assignee;
    private AgentProfile follower;

    @BeforeEach
    void setUp() {
        Session session = Session.getInstance(new Properties());
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(session));
        doAnswer(inv -> {
            outbox.add(EmailServiceTicketNotificationTest.asSent(inv.getArgument(0)));
            return null;
        }).when(mailSender).send(any(MimeMessage.class));

        unique = UUID.randomUUID().toString().substring(0, 8);
        requester = "customer-" + unique + "@example.com";
        admin = agent("Admin", true);
        assignee = agent("Ada", false);
        follower = agent("Finn", false);
    }

    @AfterEach
    void tearDown() {
        settle();
        settings.delete(TicketMailSettings.NOTIFY_AGENTS);
        settings.delete(TicketMailSettings.NOTIFY_REQUESTERS);
        for (Long id : createdTickets) {
            followers.deleteAll(followers.findByTicketId(id));
            tickets.deleteById(id);
        }
        createdAgents.forEach(agents::deleteById);
    }

    private AgentProfile agent(String name, boolean isAdmin) {
        AgentProfile profile = new AgentProfile();
        profile.setName(name + " " + unique);
        profile.setEmail(name.toLowerCase() + "-" + unique + "@example.com");
        profile.setAgent(true);
        profile.setAdmin(isAdmin);
        profile = agents.save(profile);
        createdAgents.add(profile.getId());
        return profile;
    }

    private Ticket newTicket() {
        Ticket ticket = ticketService.create("Printer on fire " + unique, "<p>It is <b>really</b> on fire</p>",
                "Casey Customer", requester, TicketPriority.HIGH, null);
        createdTickets.add(ticket.getId());
        return ticket;
    }

    private void follow(Ticket ticket, AgentProfile agent) {
        followers.save(new TicketFollower(ticket.getId(), String.valueOf(agent.getId())));
    }

    private List<MimeMessage> mailFor(Ticket ticket) {
        List<MimeMessage> mine = new ArrayList<>();
        for (MimeMessage message : outbox) {
            try {
                String[] id = message.getHeader("X-Escalated-Ticket-Id");
                if (id != null && id[0].equals(String.valueOf(ticket.getId()))) {
                    mine.add(message);
                }
            } catch (Exception unreadable) {
                // Not one of ours.
            }
        }
        return mine;
    }

    /** Waits for {@code count} emails about the ticket in all, then for any stragglers. */
    private List<MimeMessage> awaitMail(Ticket ticket, int count) {
        await().atMost(PATIENCE).until(() -> mailFor(ticket).size() >= count);
        settle();
        List<MimeMessage> all = mailFor(ticket);
        assertThat(all).hasSize(count);
        return all;
    }

    private static void settle() {
        await().pollDelay(SETTLE).atMost(PATIENCE).until(() -> true);
    }

    private static List<String> to(List<MimeMessage> messages) throws Exception {
        List<String> out = new ArrayList<>();
        for (MimeMessage message : messages) {
            assertThat(message.getAllRecipients()).as("one recipient per message").hasSize(1);
            out.add(((InternetAddress) message.getAllRecipients()[0]).getAddress());
        }
        return out;
    }

    private static String text(Part part) throws Exception {
        if (part.isMimeType("text/plain")) {
            return (String) part.getContent();
        }
        StringBuilder out = new StringBuilder();
        if (part.getContent() instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart child = multipart.getBodyPart(i);
                out.append(text(child));
            }
        }
        return out.toString();
    }

    @Test
    void withBothSwitchesOffNothingIsSent() {
        Ticket ticket = newTicket();
        follow(ticket, follower);
        ticketService.assign(ticket.getId(), assignee.getId(), admin.getEmail());
        ticketService.addReply(ticket.getId(), "Help", "Casey", requester, "customer", false);
        ticketService.addReply(ticket.getId(), "On it", assignee.getName(), assignee.getEmail(), "agent", false);
        ticketService.changeStatus(ticket.getId(), TicketStatus.RESOLVED, assignee.getEmail());

        settle();
        settle();
        assertThat(mailFor(ticket)).isEmpty();
    }

    @Test
    void theRequesterSwitchAloneSendsNoAgentMail() throws Exception {
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);
        Ticket ticket = newTicket();
        List<MimeMessage> created = awaitMail(ticket, 1);
        assertThat(to(created)).containsExactly(requester);

        MimeMessage receipt = created.get(0);
        assertThat(receipt.getSubject()).isEqualTo("[" + ticket.getTicketNumber() + "] New Ticket: " + ticket.getSubject());
        assertThat(receipt.getHeader("Message-ID")[0]).isEqualTo("<ticket-" + ticket.getId() + "@support.example.com>");
        String replyTo = ((InternetAddress) receipt.getReplyTo()[0]).getAddress();
        assertThat(MessageIdUtil.verifyReplyTo(replyTo, "notification-test-secret")).contains(ticket.getId());
        assertThat(text(receipt)).contains("We have received your support request.", "It is really on fire",
                "View ticket: https://support.example.com/escalated/" + ticket.getTicketNumber());

        // Assignment and customer replies are agent mail.
        follow(ticket, follower);
        ticketService.assign(ticket.getId(), assignee.getId(), admin.getEmail());
        ticketService.addReply(ticket.getId(), "More detail", "Casey", requester, "customer", false);
        settle();
        awaitMail(ticket, 1);
    }

    @Test
    void eachStepOfATicketsLifeMailsLaravelsRecipients() throws Exception {
        switches.save(TicketMailSettings.NOTIFY_AGENTS, true);
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);

        // New and unassigned: the requester only (no department or all-agent mail).
        Ticket ticket = newTicket();
        assertThat(to(awaitMail(ticket, 1))).containsExactly(requester);
        follow(ticket, follower);

        // Assigned by an admin: the new assignee.
        ticketService.assign(ticket.getId(), assignee.getId(), admin.getEmail());
        List<MimeMessage> afterAssign = awaitMail(ticket, 2);
        MimeMessage assigned = afterAssign.get(1);
        assertThat(to(List.of(assigned))).containsExactly(assignee.getEmail());
        assertThat(assigned.getSubject()).isEqualTo("[" + ticket.getTicketNumber() + "] Ticket Assigned to You");
        assertThat(assigned.getHeader("In-Reply-To")[0]).isEqualTo("<ticket-" + ticket.getId() + "@support.example.com>");
        assertThat(text(assigned)).contains(
                "View ticket: https://support.example.com/escalated/agent/tickets/" + ticket.getTicketNumber());

        // Assigning it to yourself: nothing.
        ticketService.assign(ticket.getId(), assignee.getId(), assignee.getEmail());
        awaitMail(ticket, 2);

        // A customer reply: the assignee and the follower, not the requester.
        Reply customer = ticketService.addReply(ticket.getId(), "Still burning", "Casey", requester, "customer", false);
        List<MimeMessage> afterCustomer = awaitMail(ticket, 4).subList(2, 4);
        assertThat(to(afterCustomer)).containsExactlyInAnyOrder(assignee.getEmail(), follower.getEmail());
        for (MimeMessage message : afterCustomer) {
            assertThat(message.getHeader("Message-ID")[0])
                    .isEqualTo("<ticket-" + ticket.getId() + "-reply-" + customer.getId() + "@support.example.com>");
            assertThat(message.getHeader("References")[0]).isEqualTo("<ticket-" + ticket.getId() + "@support.example.com>");
            assertThat(message.getReplyTo()).hasSize(1);
            assertThat(text(message)).contains("The customer has replied", "Still burning");
        }

        // The assignee's reply: the requester and the follower, not its author.
        ticketService.addReply(ticket.getId(), "Unplug it", assignee.getName(), assignee.getEmail(), "agent", false);
        assertThat(to(awaitMail(ticket, 6).subList(4, 6))).containsExactlyInAnyOrder(requester, follower.getEmail());

        // An internal note: nobody.
        ticketService.addReply(ticket.getId(), "Customer is on the old plan", assignee.getName(),
                assignee.getEmail(), "agent", true);
        awaitMail(ticket, 6);

        // Resolved by the assignee: the requester and the follower.
        ticketService.changeStatus(ticket.getId(), TicketStatus.RESOLVED, assignee.getEmail());
        List<MimeMessage> resolved = awaitMail(ticket, 8).subList(6, 8);
        assertThat(to(resolved)).containsExactlyInAnyOrder(requester, follower.getEmail());
        assertThat(resolved.get(0).getSubject()).isEqualTo("[" + ticket.getTicketNumber() + "] Status Updated: Resolved");

        // Reopened by the follower: the requester only; nobody hears about their own change.
        ticketService.changeStatus(ticket.getId(), TicketStatus.REOPENED, follower.getEmail());
        assertThat(to(awaitMail(ticket, 9).subList(8, 9))).containsExactly(requester);
    }

    @Test
    void internalNotesAreNeverEmailed() throws Exception {
        switches.save(TicketMailSettings.NOTIFY_AGENTS, true);
        switches.save(TicketMailSettings.NOTIFY_REQUESTERS, true);
        Ticket ticket = newTicket();
        awaitMail(ticket, 1);
        follow(ticket, follower);
        ticketService.assign(ticket.getId(), assignee.getId(), admin.getEmail());
        awaitMail(ticket, 2);

        // Not to the requester, and (as in escalated-laravel) not to the assignee or followers either.
        ticketService.addReply(ticket.getId(), "Customer is on the old plan", admin.getName(), admin.getEmail(),
                "agent", true);
        settle();

        assertThat(to(awaitMail(ticket, 2))).containsExactly(requester, assignee.getEmail());

        // Nor does the note ride along on a later status mail to the requester, assignee or follower.
        ticketService.changeStatus(ticket.getId(), TicketStatus.RESOLVED, assignee.getEmail());
        List<MimeMessage> all = awaitMail(ticket, 4);
        assertThat(to(all.subList(2, 4))).containsExactlyInAnyOrder(requester, follower.getEmail());
        for (MimeMessage message : all) {
            assertThat(text(message)).doesNotContain("old plan");
        }
    }

    @Test
    void theAgentSwitchAloneSendsNoRequesterMail() throws Exception {
        switches.save(TicketMailSettings.NOTIFY_AGENTS, true);
        Ticket ticket = newTicket();
        follow(ticket, follower);
        settle();
        assertThat(mailFor(ticket)).isEmpty();

        ticketService.addReply(ticket.getId(), "Anyone?", "Casey", requester, "customer", false);
        // Unassigned: the follower only.
        assertThat(to(awaitMail(ticket, 1))).containsExactly(follower.getEmail());

        ticketService.addReply(ticket.getId(), "Yes", follower.getName(), follower.getEmail(), "agent", false);
        ticketService.changeStatus(ticket.getId(), TicketStatus.RESOLVED, follower.getEmail());
        settle();
        awaitMail(ticket, 1);
    }
}
