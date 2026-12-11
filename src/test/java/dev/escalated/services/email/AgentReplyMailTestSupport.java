package dev.escalated.services.email;

import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedProperties.AgentRepliesProperties;
import dev.escalated.config.EscalatedProperties.ReopenOnReplyProperties;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.TicketFollowerRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.EmailServiceTicketNotificationTest;
import dev.escalated.services.SettingsService;
import dev.escalated.services.TicketService;
import dev.escalated.services.email.inbound.InboundEmailService;
import dev.escalated.services.email.inbound.InboundMessage;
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
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Shared set-up for the agent reply by email tests: the same context as
 * {@link TicketNotificationMailTest} (so the suite builds it once), agent replies switched on in
 * configuration for each test and put back afterwards, a staff member and a customer ticket, and
 * every sent message captured.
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
abstract class AgentReplyMailTestSupport {

    static final String SECRET = "notification-test-secret";
    static final String DOMAIN = "support.example.com";
    static final Duration PATIENCE = Duration.ofSeconds(10);
    static final Duration SETTLE = Duration.ofMillis(400);

    @Autowired protected InboundEmailService inbound;
    @Autowired protected TicketService ticketService;
    @Autowired protected TicketRepository tickets;
    @Autowired protected AgentProfileRepository agents;
    @Autowired protected TicketFollowerRepository followers;
    @Autowired protected SettingsService settings;
    @Autowired protected TicketMailSettings switches;
    @Autowired protected EscalatedProperties properties;

    @MockitoBean protected JavaMailSender mailSender;

    protected final List<MimeMessage> outbox = new CopyOnWriteArrayList<>();
    protected final List<Long> createdTickets = new ArrayList<>();
    protected final List<Long> createdAgents = new ArrayList<>();
    protected String unique;
    protected String customer;
    protected AgentProfile agent;
    protected Ticket ticket;

    private String savedVisibility;

    @BeforeEach
    void setUpAgentReplies() {
        Session session = Session.getInstance(new Properties());
        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(session));
        doAnswer(inv -> {
            outbox.add(EmailServiceTicketNotificationTest.asSent(inv.getArgument(0)));
            return null;
        }).when(mailSender).send(any(MimeMessage.class));

        savedVisibility = properties.getVisibility();
        AgentRepliesProperties replies = new AgentRepliesProperties();
        replies.setEnabled(true);
        // The authserv-id dmarcPass() writes: our own receiving server.
        replies.setTrustedAuthservIds(new ArrayList<>(List.of("mx." + DOMAIN)));
        properties.getEmail().setAgentReplies(replies);
        properties.getEmail().setReopenOnReply(new ReopenOnReplyProperties());
        properties.getEmail().setStripQuotedRequesterReplies(false);

        unique = UUID.randomUUID().toString().substring(0, 8);
        customer = "sam-" + unique + "@customer.test";
        agent = agent("dana", false);
        ticket = ticketService.create("Printer on fire " + unique, "It is on fire", "Sam Customer", customer,
                TicketPriority.HIGH, null);
        createdTickets.add(ticket.getId());
    }

    @AfterEach
    void tearDownAgentReplies() {
        settle();
        properties.getEmail().setAgentReplies(new AgentRepliesProperties());
        properties.getEmail().setReopenOnReply(new ReopenOnReplyProperties());
        properties.getEmail().setStripQuotedRequesterReplies(false);
        properties.setVisibility(savedVisibility);
        for (String key : InboundEmailSettings.AGENT_REPLY_KEYS) {
            settings.delete(key);
        }
        for (String key : InboundEmailSettings.REPLY_HANDLING_KEYS) {
            settings.delete(key);
        }
        settings.delete(TicketMailSettings.NOTIFY_AGENTS);
        settings.delete(TicketMailSettings.NOTIFY_REQUESTERS);
        for (Long id : createdTickets) {
            followers.deleteAll(followers.findByTicketId(id));
            tickets.findById(id).ifPresent(tickets::delete);
        }
        createdAgents.forEach(agents::deleteById);
    }

    protected AgentProfile agent(String name, boolean isAdmin) {
        AgentProfile profile = new AgentProfile();
        profile.setName(name + " " + unique);
        profile.setEmail(name + "-" + unique + "@example.com");
        profile.setAgent(true);
        profile.setAdmin(isAdmin);
        profile = agents.save(profile);
        createdAgents.add(profile.getId());
        return profile;
    }

    protected static SenderAuthentication.Result dmarcPass(String domain) {
        return SenderAuthentication.fromAuthenticationResults("mx." + DOMAIN + "; dmarc=pass header.from=" + domain);
    }

    protected String agentAddress(Ticket on, AgentProfile who) {
        return MessageIdUtil.buildAgentReplyTo(on.getId(), String.valueOf(who.getId()), SECRET, DOMAIN);
    }

    /** An emailed reply from the agent to {@code to}, passing DMARC for example.com. */
    protected InboundMessage agentEmail(String to) {
        return email(agent.getEmail(), to, "The replacement ships Monday.", null, Map.of(), dmarcPass("example.com"));
    }

    protected static InboundMessage email(String from, String to, String text, String html, Map<String, String> headers,
                                          SenderAuthentication.Result authentication) {
        return new InboundMessage(from, "Sender", to, "RE: Printer on fire", text, html,
                "<" + UUID.randomUUID() + "@example.com>", null, null, headers, List.of(), authentication);
    }

    protected InboundEmailService.ProcessResult process(InboundMessage message) {
        return inbound.process(message);
    }

    protected List<Reply> replies(Ticket on) {
        return ticketService.getReplies(on.getId());
    }

    /** The rejection notices sent to {@code address}. */
    protected List<MimeMessage> noticesTo(String address) throws Exception {
        List<MimeMessage> out = new ArrayList<>();
        for (MimeMessage message : outbox) {
            String subject = message.getSubject();
            if (subject != null && subject.endsWith("did not post")
                    && ((InternetAddress) message.getAllRecipients()[0]).getAddress().equalsIgnoreCase(address)) {
                out.add(message);
            }
        }
        return out;
    }

    /** Ticket notification emails about {@code on}. */
    protected List<MimeMessage> mailFor(Ticket on) {
        List<MimeMessage> mine = new ArrayList<>();
        for (MimeMessage message : outbox) {
            try {
                String[] id = message.getHeader("X-Escalated-Ticket-Id");
                if (id != null && id[0].equals(String.valueOf(on.getId()))) {
                    mine.add(message);
                }
            } catch (Exception unreadable) {
                // Not one of ours.
            }
        }
        return mine;
    }

    protected static String recipient(MimeMessage message) throws Exception {
        return ((InternetAddress) message.getAllRecipients()[0]).getAddress();
    }

    protected static String replyTo(MimeMessage message) throws Exception {
        return message.getReplyTo() == null ? null : ((InternetAddress) message.getReplyTo()[0]).getAddress();
    }

    protected static String text(Part part) throws Exception {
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

    protected static void settle() {
        await().pollDelay(SETTLE).atMost(PATIENCE).until(() -> true);
    }
}
