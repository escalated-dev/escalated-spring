package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * A mail provider retries a delivery it saw no answer to, so the same message (same Message-ID)
 * can arrive twice, including one that was refused the first time. A redelivery must never
 * answer 500, or the provider keeps retrying it.
 */
class InboundRedeliveryTest extends AgentReplyMailTestSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private WebApplicationContext context;

    private MockMvc mvc;

    @BeforeEach
    void setUpMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private static String postmark(String from, String to, String subject, String text, String messageId,
                                   String inReplyTo) throws Exception {
        var root = JSON.createObjectNode();
        root.put("From", from);
        root.put("To", to);
        root.put("Subject", subject);
        root.put("TextBody", text);
        root.put("MessageID", messageId);
        var headers = root.putArray("Headers");
        if (inReplyTo != null) {
            headers.addObject().put("Name", "In-Reply-To").put("Value", inReplyTo);
        }
        return JSON.writeValueAsString(root);
    }

    private JsonNode deliver(String payload) throws Exception {
        MockHttpServletResponse response = mvc.perform(post("/escalated/webhook/email/inbound")
                        .param("adapter", "postmark")
                        .header("X-Escalated-Inbound-Secret", SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(202);
        JsonNode body = JSON.readTree(response.getContentAsString());
        if (body.hasNonNull("ticketId") && body.path("ticketId").asLong() != ticket.getId()) {
            createdTickets.add(body.path("ticketId").asLong());
        }
        return body;
    }

    private static String messageId() {
        return "<" + UUID.randomUUID() + "@mail.customer.test>";
    }

    @Test
    void aNewTicketDeliveredTwiceNeverAnswers500() throws Exception {
        String payload = postmark("new-" + unique + "@customer.test", "support@" + DOMAIN, "Help " + unique,
                "My order never came.", messageId(), null);

        long before = tickets.count();
        var first = deliver(payload);
        var retry = deliver(payload);
        assertThat(first.path("outcome").asText()).isEqualTo("created_new");
        assertThat(retry.path("ticketId").asLong()).isPositive().isEqualTo(first.path("ticketId").asLong());
        assertThat(tickets.count() - before).isEqualTo(1);
    }

    @Test
    void differentSendersAndMissingIdsStayIndependent() throws Exception {
        String id = messageId();
        String address = "support@" + DOMAIN;
        var first = deliver(postmark(customer, address, "Help", "First", id, null));
        var other = deliver(postmark("other-" + unique + "@example.test", address, "Help", "Second", id, null));
        assertThat(other.path("ticketId")).isNotEqualTo(first.path("ticketId"));
        String blank = postmark(customer, address, "Help", "Without ID", " ", null);
        assertThat(deliver(blank).path("ticketId")).isNotEqualTo(deliver(blank).path("ticketId"));
    }

    @Test
    void aReplyDeliveredTwiceNeverAnswers500() throws Exception {
        String payload = postmark(customer, MessageIdUtil.buildReplyTo(ticket.getId(), SECRET, DOMAIN),
                "RE: Printer on fire", "Still on fire.", messageId(),
                MessageIdUtil.buildMessageId(ticket.getId(), null, DOMAIN));

        var first = deliver(payload);
        var retry = deliver(payload);
        assertThat(first.path("outcome").asText()).isEqualTo("replied_to_existing");
        assertThat(retry.path("replyId").asLong()).isPositive().isEqualTo(first.path("replyId").asLong());
        assertThat(replies(ticket)).hasSize(1);
    }

    @Test
    void aRefusedMessageDeliveredTwiceNeverAnswers500() throws Exception {
        // An agent reply from the wrong sender: refused, and refused again on the retry.
        String payload = postmark("attacker-" + unique + "@evil.test", agentAddress(ticket, agent),
                "RE: Printer on fire", "Refund approved", messageId(), null);

        assertThat(deliver(payload).path("outcome").asText()).isEqualTo("rejected");
        assertThat(deliver(payload).path("outcome").asText()).isEqualTo("rejected");
        assertThat(replies(ticket)).isEmpty();
    }
}
