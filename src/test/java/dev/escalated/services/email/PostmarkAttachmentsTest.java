package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.models.Attachment;
import dev.escalated.repositories.AttachmentRepository;
import dev.escalated.services.email.inbound.AttachmentStorage;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

/**
 * Postmark sends each file of an inbound message, inline images included, base64-encoded in the
 * webhook's {@code Attachments}. They are saved on the ticket or reply the message created, under
 * the upload rules, and a redelivery of the same message saves nothing again.
 */
class PostmarkAttachmentsTest extends AgentReplyMailTestSupport {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] PDF = "%PDF-1.4 report".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PNG = "PNG image bytes".getBytes(StandardCharsets.UTF_8);

    @Autowired private WebApplicationContext context;
    @Autowired private AttachmentRepository attachments;

    @MockitoBean private AttachmentStorage storage;

    private MockMvc mvc;

    @BeforeEach
    void setUpMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(storage.put(anyString(), any(), anyString())).thenAnswer(inv -> "stored/" + inv.getArgument(0));
    }

    @AfterEach
    void removeAttachments() {
        for (Long id : createdTickets) {
            attachments.deleteAll(attachments.findByTicketId(id));
        }
    }

    private static String postmark(String from, String to, String subject, String messageId, String inReplyTo)
            throws Exception {
        var root = JSON.createObjectNode();
        root.put("From", from);
        root.put("To", to);
        root.put("Subject", subject);
        root.put("TextBody", "See the attached report.");
        root.put("MessageID", messageId);
        var headers = root.putArray("Headers");
        if (inReplyTo != null) {
            headers.addObject().put("Name", "In-Reply-To").put("Value", inReplyTo);
        }
        var files = root.putArray("Attachments");
        files.addObject().put("Name", "report.pdf").put("ContentType", "application/pdf")
                .put("ContentLength", PDF.length).put("Content", Base64.getEncoder().encodeToString(PDF));
        files.addObject().put("Name", "image001.png").put("ContentType", "image/png")
                .put("ContentLength", PNG.length).put("ContentID", "image001.png@01DA0000.00000000")
                .put("Content", Base64.getEncoder().encodeToString(PNG));
        files.addObject().put("Name", "run.exe").put("ContentType", "application/x-msdownload")
                .put("ContentLength", 2).put("Content", Base64.getEncoder().encodeToString("MZ".getBytes()));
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
    void theFilesOfANewTicketAreSavedOnceUnderTheUploadRules() throws Exception {
        String payload = postmark("new-" + unique + "@customer.test", "support@" + DOMAIN, "Report " + unique,
                messageId(), null);

        JsonNode first = deliver(payload);
        JsonNode retry = deliver(payload);

        assertThat(first.path("outcome").asText()).isEqualTo("created_new");
        assertThat(retry.path("ticketId").asLong()).isEqualTo(first.path("ticketId").asLong());
        List<Attachment> saved = attachments.findByTicketId(first.path("ticketId").asLong());
        assertThat(saved).extracting(Attachment::getFileName).containsExactlyInAnyOrder("report.pdf", "image001.png");
        assertThat(saved).extracting(Attachment::getMimeType)
                .containsExactlyInAnyOrder("application/pdf", "image/png");
        assertThat(saved).allSatisfy(row -> assertThat(row.getReply()).isNull());
        verify(storage, times(1)).put(eq("report.pdf"), eq(PDF), eq("application/pdf"));
        verify(storage, times(1)).put(eq("image001.png"), eq(PNG), eq("image/png"));
        verify(storage, times(2)).put(anyString(), any(), anyString());
    }

    @Test
    void theFilesOfAReplyAreSavedOnThatReply() throws Exception {
        String payload = postmark(customer, MessageIdUtil.buildReplyTo(ticket.getId(), SECRET, DOMAIN),
                "RE: Printer on fire", messageId(), MessageIdUtil.buildMessageId(ticket.getId(), null, DOMAIN));

        JsonNode body = deliver(payload);

        assertThat(body.path("outcome").asText()).isEqualTo("replied_to_existing");
        List<Attachment> saved = attachments.findByReplyId(body.path("replyId").asLong());
        assertThat(saved).extracting(Attachment::getFileName).containsExactlyInAnyOrder("report.pdf", "image001.png");
    }
}
