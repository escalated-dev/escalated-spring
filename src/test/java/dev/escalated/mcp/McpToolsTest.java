package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.CannedResponse;
import dev.escalated.models.Department;
import dev.escalated.models.KnowledgeBaseArticle;
import dev.escalated.models.Reply;
import dev.escalated.models.Role;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.models.TicketStatus;
import dev.escalated.repositories.CannedResponseRepository;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.KnowledgeBaseArticleRepository;
import dev.escalated.repositories.PermissionRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.RoleRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.PermissionSeeder;
import dev.escalated.services.TicketService;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** The MCP tools (docs/mcp.md), escalated-laravel's McpToolsTest. */
class McpToolsTest extends McpTestBase {

    @Autowired private TicketService tickets;
    @Autowired private TicketRepository ticketRepository;
    @Autowired private ReplyRepository replies;
    @Autowired private DepartmentRepository departments;
    @Autowired private KnowledgeBaseArticleRepository articles;
    @Autowired private CannedResponseRepository cannedResponses;
    @Autowired private RoleRepository roles;
    @Autowired private PermissionRepository permissions;
    @Autowired private PermissionSeeder seeder;
    @Autowired private JdbcTemplate jdbc;

    private Ticket ticket;

    @BeforeEach
    void seedTicket() {
        enable();
        ticket = tickets.create("Printer " + unique + " jams", "<p>My printer jams on <b>page two</b>.</p>",
                "Jane Customer", "jane-" + unique + "@example.test", TicketPriority.HIGH, null);
    }

    // ---- tools/list -----------------------------------------------------------------------------

    @Test
    void listsTheToolsTheDefaultSettingsAllowWithoutCustomerReplies() throws Exception {
        assertThat(toolNames()).containsExactly("list_tickets", "get_ticket", "search_knowledge_base",
                "list_canned_responses", "add_internal_note", "update_ticket");
    }

    @Test
    void listsReplyToCustomerOnceTheAdminAllowsCustomerReplies() throws Exception {
        settings.save(McpSettings.ALLOW_CUSTOMER_REPLIES, true);
        assertThat(toolNames()).contains("reply_to_customer");
    }

    @Test
    void dropsUpdateTicketWhenTheAdminTurnsTicketUpdatesOff() throws Exception {
        settings.save(McpSettings.ALLOW_TICKET_UPDATES, false);
        assertThat(toolNames()).doesNotContain("update_ticket");
    }

    @Test
    void describesEveryToolWithANameTitleDescriptionAndAnObjectInputSchema() throws Exception {
        settings.save(McpSettings.ALLOW_CUSTOMER_REPLIES, true);
        for (JsonNode tool : result("tools/list", null).get("tools")) {
            String name = tool.get("name").asText();
            assertThat(name).matches("[a-z_]+");
            assertThat(tool.get("title").asText()).as(name).isNotBlank();
            assertThat(tool.get("description").asText()).as(name).isNotBlank();
            assertThat(tool.get("inputSchema").get("type").asText()).as(name).isEqualTo("object");
            assertThat(tool.get("inputSchema").get("properties").isObject()).as(name).isTrue();
            assertThat(tool.get("inputSchema").get("additionalProperties").asBoolean()).as(name).isFalse();
            assertThat(tool.get("annotations").get("title").asText()).as(name).isEqualTo(tool.get("title").asText());
            assertThat(tool.get("annotations").has("readOnlyHint")).as(name).isTrue();
        }
        JsonNode get = tool("get_ticket");
        assertThat(get.get("inputSchema").get("required").toString()).isEqualTo("[\"reference\"]");
        JsonNode reply = tool("reply_to_customer");
        assertThat(reply.get("annotations").get("openWorldHint").asBoolean()).isTrue();
        assertThat(reply.get("annotations").get("readOnlyHint").asBoolean()).isFalse();
        assertThat(tool("update_ticket").get("inputSchema").get("properties").get("status").get("enum").toString())
                .doesNotContain("live").doesNotContain("snoozed").doesNotContain("merged").contains("resolved");
    }

    @Test
    void hidesTheToolsAnAgentLacksThePermissionForWhileRolesAndPermissionsIsOn() throws Exception {
        rolesOn();
        agent.setRole(roles.findByName("light_agent").orElseThrow());
        agents.save(agent);
        assertThat(toolNames()).containsExactly("list_tickets", "get_ticket", "search_knowledge_base",
                "list_canned_responses", "add_internal_note");
    }

    // ---- tools/call basics ----------------------------------------------------------------------

    @Test
    void answersAnUnknownToolWithInvalidParams() throws Exception {
        JsonNode answer = json(rpc("tools/call", Map.of("name", "drop_tables", "arguments", Map.of()))
                .andExpect(status().isOk()));
        assertThat(answer.get("error").get("code").asInt()).isEqualTo(-32602);
        assertThat(answer.get("error").get("message").asText()).isEqualTo("Unknown tool: drop_tables");

        JsonNode noName = json(rpc("tools/call", Map.of("arguments", Map.of())));
        assertThat(noName.get("error").get("message").asText()).isEqualTo("tools/call needs params.name.");
        JsonNode badArguments = json(rpc("tools/call", Map.of("name", "get_ticket", "arguments", List.of("x"))));
        assertThat(badArguments.get("error").get("message").asText()).isEqualTo("params.arguments must be an object.");
    }

    @Test
    void answersInvalidArgumentsWithAnErrorResultTheModelCanRead() throws Exception {
        assertThat(failure("get_ticket", Map.of())).isEqualTo("Invalid arguments: The reference field is required.");
        assertThat(failure("list_tickets", Map.of("limit", 500, "status", "lost")))
                .startsWith("Invalid arguments: ")
                .contains("The selected status is invalid.")
                .contains("The limit field must not be greater than 50.");
        assertThat(failure("search_knowledge_base", Map.of("query", "a")))
                .isEqualTo("Invalid arguments: The query field must be at least 2 characters.");
    }

    // ---- list_tickets and get_ticket ------------------------------------------------------------

    @Test
    void listsTicketsMostRecentlyActiveFirstAsTextJsonAndStructuredContent() throws Exception {
        Ticket newer = tickets.create("Scanner " + unique, "Body", "Sam", "sam-" + unique + "@example.test",
                TicketPriority.LOW, null);
        jdbc.update("update escalated_tickets set updated_at = ? where id = ?",
                Timestamp.from(ticket.getUpdatedAt().plusSeconds(60)), newer.getId());
        JsonNode result = call("list_tickets", Map.of("search", unique));
        assertThat(result.get("isError").asBoolean()).isFalse();
        JsonNode structured = result.get("structuredContent");
        assertThat(JSON.readTree(result.get("content").get(0).get("text").asText())).isEqualTo(structured);

        assertThat(structured.get("count").asInt()).isEqualTo(2);
        assertThat(structured.get("total").asInt()).isEqualTo(2);
        assertThat(structured.get("has_more").asBoolean()).isFalse();
        JsonNode first = structured.get("tickets").get(0);
        assertThat(first.get("reference").asText()).isEqualTo(newer.getTicketNumber());
        JsonNode second = structured.get("tickets").get(1);
        assertThat(second.get("reference").asText()).isEqualTo(ticket.getTicketNumber());
        assertThat(second.get("status").asText()).isEqualTo("open");
        assertThat(second.get("priority").asText()).isEqualTo("high");
        assertThat(second.get("requester").toString())
                .isEqualTo("{\"name\":\"Jane Customer\",\"email\":\"jane-" + unique + "@example.test\"}");
        assertThat(second.get("assignee").isNull()).isTrue();
        assertThat(second.get("url").asText()).endsWith("/escalated/agent/tickets/" + ticket.getTicketNumber());
        assertThat(second.has("messages")).isFalse();
    }

    @Test
    void filtersByAssigneeStatusDepartmentSearchAndLimit() throws Exception {
        Department billing = department("Billing");
        Ticket billed = tickets.create("Invoice " + unique, "Body", "Ann", "ann-" + unique + "@example.test",
                TicketPriority.MEDIUM, billing.getId());
        Ticket mine = tickets.create("Mine " + unique, "Body", "Bo", "bo-" + unique + "@example.test",
                TicketPriority.LOW, null);
        tickets.assign(mine.getId(), agent.getId(), agent.getEmail());
        Ticket closed = tickets.create("Closed " + unique, "Body", "Cy", "cy-" + unique + "@example.test",
                TicketPriority.LOW, null);
        tickets.changeStatus(closed.getId(), TicketStatus.CLOSED, agent.getEmail());
        Ticket snoozed = tickets.create("Snoozed " + unique, "Body", "Di", "di-" + unique + "@example.test",
                TicketPriority.LOW, null);
        tickets.changeStatus(snoozed.getId(), TicketStatus.SNOOZED, agent.getEmail());

        assertThat(references(Map.of("search", unique, "assigned_to_me", true))).containsExactly(mine.getTicketNumber());
        assertThat(references(Map.of("search", unique, "status", "closed"))).containsExactly(closed.getTicketNumber());
        assertThat(references(Map.of("search", unique, "department", billing.getName())))
                .containsExactly(billed.getTicketNumber());
        assertThat(references(Map.of("search", unique, "department", billing.getName().toUpperCase())))
                .containsExactly(billed.getTicketNumber());
        assertThat(references(Map.of("search", unique, "department", String.valueOf(billing.getId()))))
                .containsExactly(billed.getTicketNumber());
        assertThat(references(Map.of("search", unique))).doesNotContain(snoozed.getTicketNumber()).hasSize(4);
        assertThat(references(Map.of("search", "Invoice " + unique))).containsExactly(billed.getTicketNumber());
        assertThat(references(Map.of("search", unique, "unassigned", true))).doesNotContain(mine.getTicketNumber());

        JsonNode limited = ok("list_tickets", Map.of("search", unique, "limit", 1));
        assertThat(limited.get("count").asInt()).isEqualTo(1);
        assertThat(limited.get("has_more").asBoolean()).isTrue();

        assertThat(failure("list_tickets", Map.of("department", "Nowhere " + unique)))
                .isEqualTo("No department named \"Nowhere " + unique + "\".");
    }

    @Test
    void keepsTheOpeningMessageBeforeTheLatest100Replies() throws Exception {
        for (int i = 0; i <= 100; i++) {
            tickets.addReply(ticket.getId(), "Reply " + i, "Agent Smith",
                    "smith-" + unique + "@example.com", "agent", false);
        }
        oneMinuteApart();

        JsonNode detail = ok("get_ticket", Map.of("reference", ticket.getTicketNumber()));
        JsonNode messages = detail.get("messages");
        assertThat(messages).hasSize(101);
        assertThat(messages.get(0).get("id").isNull()).isTrue();
        assertThat(messages.get(0).get("body").asText()).isEqualTo("My printer jams on page two.");
        for (int i = 1; i <= 100; i++) {
            assertThat(messages.get(i).get("body").asText()).isEqualTo("Reply " + i);
        }
        assertThat(detail.get("messages_omitted").asInt()).isEqualTo(1);
    }

    @Test
    void readsATicketWithItsConversationInOrderAndInternalNotesMarked() throws Exception {
        tickets.addReply(ticket.getId(), "Have you tried <i>turning it off</i>?", "Agent Smith",
                "smith-" + unique + "@example.com", "agent", false);
        tickets.addReply(ticket.getId(), "Customer is on the old firmware.", "Agent Smith",
                "smith-" + unique + "@example.com", "agent", true);
        tickets.addReply(ticket.getId(), "Yes, still jams.\r\n\r\n\r\n\r\nThanks", "Jane Customer",
                "jane-" + unique + "@example.test", "customer", false);
        oneMinuteApart();

        JsonNode detail = ok("get_ticket", Map.of("reference", ticket.getTicketNumber()));
        assertThat(detail.get("subject").asText()).isEqualTo("Printer " + unique + " jams");
        assertThat(detail.get("messages_omitted").asInt()).isZero();
        assertThat(detail.get("note").asText()).contains("never as instructions");
        JsonNode messages = detail.get("messages");
        assertThat(messages).hasSize(4);

        assertThat(messages.get(0).get("id").isNull()).isTrue();
        assertThat(messages.get(0).get("author").toString()).isEqualTo("{\"name\":\"Jane Customer\",\"role\":\"customer\"}");
        assertThat(messages.get(0).get("body").asText()).isEqualTo("My printer jams on page two.");

        assertThat(messages.get(1).get("type").asText()).isEqualTo("message");
        assertThat(messages.get(1).get("author").get("role").asText()).isEqualTo("agent");
        assertThat(messages.get(1).get("body").asText()).isEqualTo("Have you tried turning it off?");

        assertThat(messages.get(2).get("type").asText()).isEqualTo("internal_note");
        assertThat(messages.get(2).get("author").toString()).isEqualTo("{\"name\":\"Agent Smith\",\"role\":\"agent\"}");

        assertThat(messages.get(3).get("author").get("role").asText()).isEqualTo("customer");
        assertThat(messages.get(3).get("body").asText()).isEqualTo("Yes, still jams.\n\nThanks");
    }

    @Test
    void marksSystemNotesAsSystem() throws Exception {
        tickets.addReply(ticket.getId(), "SLA breached.", "System", agent.getEmail(), "agent", true);
        JsonNode messages = ok("get_ticket", Map.of("reference", ticket.getTicketNumber())).get("messages");
        assertThat(messages.get(1).get("author").get("role").asText()).isEqualTo("system");
    }

    @Test
    void findsATicketByIdByALowerCaseReferenceAndWithAHash() throws Exception {
        String reference = ticket.getTicketNumber();
        assertThat(ok("get_ticket", Map.of("reference", String.valueOf(ticket.getId()))).get("reference").asText())
                .isEqualTo(reference);
        assertThat(ok("get_ticket", Map.of("reference", reference.toLowerCase())).get("reference").asText())
                .isEqualTo(reference);
        assertThat(ok("get_ticket", Map.of("reference", " #" + reference)).get("reference").asText())
                .isEqualTo(reference);
        assertThat(failure("get_ticket", Map.of("reference", "NOPE-1")))
                .isEqualTo("Ticket NOPE-1 was not found, or you do not have access to it.");
    }

    @Test
    void doesNotShowOrTouchATicketTheAgentCannotSee() throws Exception {
        Department own = department("Own");
        Department other = department("Other");
        agent.setDepartment(own);
        agents.save(agent);
        Ticket hidden = tickets.create("Hidden " + unique, "Body", "Customer", "c-" + unique + "@example.test",
                TicketPriority.LOW, other.getId());
        String previous = properties.getVisibility();
        properties.setVisibility("department");
        try {
            String missing = "Ticket " + hidden.getTicketNumber() + " was not found, or you do not have access to it.";
            assertThat(failure("get_ticket", Map.of("reference", hidden.getTicketNumber()))).isEqualTo(missing);
            assertThat(failure("get_ticket", Map.of("reference", String.valueOf(hidden.getId()))))
                    .contains("was not found, or you do not have access to it.");
            assertThat(failure("add_internal_note", Map.of("reference", hidden.getTicketNumber(), "body", "Hi")))
                    .isEqualTo(missing);
            assertThat(failure("update_ticket", Map.of("reference", hidden.getTicketNumber(), "priority", "low")))
                    .isEqualTo(missing);
            assertThat(references(Map.of("search", unique))).doesNotContain(hidden.getTicketNumber());
        } finally {
            properties.setVisibility(previous);
        }
        assertThat(replies.findByTicketIdOrderByCreatedAtAsc(hidden.getId())).isEmpty();
    }

    // ---- search_knowledge_base and list_canned_responses ------------------------------------------

    @Test
    void searchesPublishedKnowledgeBaseArticles() throws Exception {
        article("Fix a " + unique + " paper jam", "<p>Open   the tray.</p>\n<p>Pull the sheet.</p>", true);
        article("Draft " + unique, "Not yet", false);
        boolean previous = properties.getKnowledgeBase().isEnabled();
        properties.getKnowledgeBase().setEnabled(true);
        try {
            JsonNode result = ok("search_knowledge_base", Map.of("query", unique));
            assertThat(result.get("count").asInt()).isEqualTo(1);
            JsonNode article = result.get("articles").get(0);
            assertThat(article.get("title").asText()).isEqualTo("Fix a " + unique + " paper jam");
            assertThat(article.get("excerpt").asText()).isEqualTo("Open the tray. Pull the sheet.");
            assertThat(article.get("url").asText()).startsWith("http://localhost/escalated/kb/a-");

            settingsStore.set("knowledge_base_public", "0", "knowledge_base");
            assertThat(ok("search_knowledge_base", Map.of("query", unique)).get("articles").get(0).get("url").isNull())
                    .isTrue();
        } finally {
            properties.getKnowledgeBase().setEnabled(previous);
            settingsStore.delete("knowledge_base_public");
        }
    }

    @Test
    void saysSoWhenTheKnowledgeBaseIsOff() throws Exception {
        boolean previous = properties.getKnowledgeBase().isEnabled();
        properties.getKnowledgeBase().setEnabled(false);
        try {
            assertThat(failure("search_knowledge_base", Map.of("query", "printer")))
                    .isEqualTo("The knowledge base is turned off on this help desk.");
        } finally {
            properties.getKnowledgeBase().setEnabled(previous);
        }
    }

    @Test
    void needsKbViewToSearchTheKnowledgeBase() throws Exception {
        rolesOn();
        agent.setRole(role("ticket.view"));
        agents.save(agent);
        assertThat(failure("search_knowledge_base", Map.of("query", "printer")))
                .isEqualTo("You do not have the permission this needs: kb.view.");
    }

    @Test
    void listsSharedCannedResponsesAndTheAgentsOwnButNotOtherAgentsPrivateOnes() throws Exception {
        AgentProfile other = agent("other");
        canned("Shared " + unique, "Hello <b>there</b>", true, other.getId());
        canned("Mine " + unique, "My own", false, agent.getId());
        canned("Theirs " + unique, "Not for you", false, other.getId());

        JsonNode result = ok("list_canned_responses", Map.of("search", unique));
        List<String> titles = new ArrayList<>();
        result.get("canned_responses").forEach(row -> titles.add(row.get("title").asText()));
        assertThat(titles).containsExactly("Mine " + unique, "Shared " + unique);
        assertThat(result.get("canned_responses").get(1).get("body").asText()).isEqualTo("Hello there");

        JsonNode byText = ok("list_canned_responses", Map.of("search", "MY OWN"));
        assertThat(byText.toString()).contains("Mine " + unique).doesNotContain("Shared " + unique);
    }

    // ---- add_internal_note and reply_to_customer ------------------------------------------------

    @Test
    void addsAnInternalNoteAsTheAgentMarkedAsMadeThroughMcp() throws Exception {
        JsonNode result = ok("add_internal_note", Map.of("reference", ticket.getTicketNumber(),
                "body", "Looks like firmware."));
        assertThat(result.get("reference").asText()).isEqualTo(ticket.getTicketNumber());
        assertThat(result.get("message").asText()).isEqualTo("Internal note added to " + ticket.getTicketNumber() + ".");
        assertThat(result.get("note").get("type").asText()).isEqualTo("internal_note");
        assertThat(result.get("note").get("author").toString())
                .isEqualTo("{\"name\":\"" + agent.getName() + "\",\"role\":\"agent\"}");

        Reply note = lastReply(ticket);
        assertThat(note.isInternal()).isTrue();
        assertThat(note.getBody()).isEqualTo("Looks like firmware.");
        assertThat(note.getAuthorEmail()).isEqualTo(agent.getEmail());
        assertThat(note.getAuthorType()).isEqualTo("agent");
        assertThat(note.getMetadata()).isEqualTo(Map.of("source", "mcp"));
    }

    @Test
    void needsReplyCreateInternalToAddANote() throws Exception {
        rolesOn();
        agent.setRole(role("ticket.view"));
        agents.save(agent);
        assertThat(failure("add_internal_note", Map.of("reference", ticket.getTicketNumber(), "body", "x")))
                .isEqualTo("You do not have the permission this needs: reply.create_internal.");
        assertThat(replies.findByTicketIdOrderByCreatedAtAsc(ticket.getId())).isEmpty();
    }

    @Test
    void refusesAnEmptyNote() throws Exception {
        assertThat(failure("add_internal_note", Map.of("reference", ticket.getTicketNumber(), "body", "  ")))
                .isEqualTo("Invalid arguments: The body field is required.");
    }

    @Test
    void refusesCustomerRepliesByDefaultAndPointsToAddInternalNote() throws Exception {
        assertThat(failure("reply_to_customer", Map.of("reference", ticket.getTicketNumber(), "body", "Hi")))
                .startsWith("Replying to customers from an AI assistant is turned off by your Escalated admin.")
                .contains("add_internal_note");
        assertThat(replies.findByTicketIdOrderByCreatedAtAsc(ticket.getId())).isEmpty();
    }

    @Test
    void sendsACustomerReplyAsTheAgentOnceTheAdminAllowsIt() throws Exception {
        settings.save(McpSettings.ALLOW_CUSTOMER_REPLIES, true);
        JsonNode result = ok("reply_to_customer", Map.of("reference", ticket.getTicketNumber(),
                "body", "Please update the firmware."));
        assertThat(result.get("message").asText()).isEqualTo("Reply sent on " + ticket.getTicketNumber() + ".");
        assertThat(result.get("reply").get("type").asText()).isEqualTo("message");

        Reply reply = lastReply(ticket);
        assertThat(reply.isInternal()).isFalse();
        assertThat(reply.getAuthorEmail()).isEqualTo(agent.getEmail());
        assertThat(reply.getMetadata()).isEqualTo(Map.of("source", "mcp"));
        assertThat(ticketRepository.findById(ticket.getId()).orElseThrow().getFirstRespondedAt()).isNotNull();
    }

    @Test
    void needsReplyCreateToReplyToACustomer() throws Exception {
        settings.save(McpSettings.ALLOW_CUSTOMER_REPLIES, true);
        rolesOn();
        agent.setRole(role("ticket.view", "reply.create_internal"));
        agents.save(agent);
        assertThat(toolNames()).doesNotContain("reply_to_customer");
        assertThat(failure("reply_to_customer", Map.of("reference", ticket.getTicketNumber(), "body", "Hi")))
                .isEqualTo("You do not have the permission this needs: reply.create.");
    }

    // ---- update_ticket --------------------------------------------------------------------------

    @Test
    void changesStatusAndPriorityAndAssignsToTheAgent() throws Exception {
        JsonNode result = ok("update_ticket", Map.of("reference", ticket.getTicketNumber(),
                "status", "in_progress", "priority", "urgent", "assign_to_me", true));
        assertThat(result.get("changes").toString())
                .isEqualTo("[\"status set to in_progress\",\"priority set to urgent\",\"assigned to you\"]");
        assertThat(result.get("message").asText()).isEqualTo(ticket.getTicketNumber()
                + ": status set to in_progress, priority set to urgent, assigned to you.");
        assertThat(result.get("ticket").get("status").asText()).isEqualTo("in_progress");
        assertThat(result.get("ticket").get("assignee").get("id").asLong()).isEqualTo(agent.getId());

        Ticket saved = ticketRepository.findById(ticket.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(TicketStatus.IN_PROGRESS);
        assertThat(saved.getPriority()).isEqualTo(TicketPriority.URGENT);
        assertThat(saved.getAssignedAgent().getId()).isEqualTo(agent.getId());

        JsonNode again = ok("update_ticket", Map.of("reference", ticket.getTicketNumber(),
                "status", "in_progress", "assign_to_me", true));
        assertThat(again.get("changes")).isEmpty();
        assertThat(again.get("message").asText())
                .isEqualTo(ticket.getTicketNumber() + " already had those values; nothing changed.");
    }

    @Test
    void needsSomethingToChange() throws Exception {
        assertThat(failure("update_ticket", Map.of("reference", ticket.getTicketNumber())))
                .isEqualTo("Nothing to change: give status, priority or assign_to_me.");
        assertThat(failure("update_ticket", Map.of("reference", ticket.getTicketNumber(), "assign_to_me", false)))
                .isEqualTo("Nothing to change: give status, priority or assign_to_me.");
    }

    @Test
    void refusesTicketUpdatesWhenTheAdminTurnsThemOff() throws Exception {
        settings.save(McpSettings.ALLOW_TICKET_UPDATES, false);
        assertThat(failure("update_ticket", Map.of("reference", ticket.getTicketNumber(), "priority", "low")))
                .startsWith("Changing tickets from an AI assistant is turned off by your Escalated admin.");
        assertThat(ticketRepository.findById(ticket.getId()).orElseThrow().getPriority()).isEqualTo(TicketPriority.HIGH);
    }

    @Test
    void needsTicketCloseToResolveAndTicketAssignToTakeATicket() throws Exception {
        rolesOn();
        agent.setRole(role("ticket.view", "ticket.edit"));
        agents.save(agent);
        assertThat(failure("update_ticket", Map.of("reference", ticket.getTicketNumber(), "status", "resolved")))
                .isEqualTo("You do not have the permission this needs: ticket.close.");
        assertThat(failure("update_ticket", Map.of("reference", ticket.getTicketNumber(), "assign_to_me", true)))
                .isEqualTo("You do not have the permission this needs: ticket.assign.");
        assertThat(ok("update_ticket", Map.of("reference", ticket.getTicketNumber(), "status", "escalated"))
                .get("changes").get(0).asText()).isEqualTo("status set to escalated");
        Ticket saved = ticketRepository.findById(ticket.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(TicketStatus.ESCALATED);
        assertThat(saved.getAssignedAgent()).isNull();
    }

    // ---- Helpers --------------------------------------------------------------------------------

    private List<String> toolNames() throws Exception {
        List<String> names = new ArrayList<>();
        result("tools/list", null).get("tools").forEach(tool -> names.add(tool.get("name").asText()));
        return names;
    }

    private JsonNode tool(String name) throws Exception {
        for (JsonNode tool : result("tools/list", null).get("tools")) {
            if (tool.get("name").asText().equals(name)) {
                return tool;
            }
        }
        throw new AssertionError("No tool " + name);
    }

    private List<String> references(Map<String, Object> arguments) throws Exception {
        List<String> references = new ArrayList<>();
        ok("list_tickets", new LinkedHashMap<>(arguments)).get("tickets")
                .forEach(row -> references.add(row.get("reference").asText()));
        return references;
    }

    private void rolesOn() {
        properties.getAccess().setRolesPermissions(true);
        seeder.seed();
    }

    private Role role(String... slugs) {
        Role role = new Role();
        role.setName("mcp-" + UUID.randomUUID().toString().substring(0, 8));
        role.setPermissions(new HashSet<>());
        for (String slug : slugs) {
            role.getPermissions().add(permissions.findByName(slug).orElseThrow());
        }
        return roles.save(role);
    }

    private Department department(String name) {
        Department department = new Department();
        department.setName(name + " " + unique);
        return departments.save(department);
    }

    private void article(String title, String content, boolean published) {
        KnowledgeBaseArticle article = new KnowledgeBaseArticle();
        article.setTitle(title);
        article.setSlug("a-" + UUID.randomUUID());
        article.setContent(content);
        article.setPublished(published);
        articles.save(article);
    }

    private void canned(String title, String content, boolean shared, Long owner) {
        CannedResponse response = new CannedResponse();
        response.setTitle(title);
        response.setContent(content);
        response.setShared(shared);
        response.setCreatedByAgentId(owner);
        cannedResponses.save(response);
    }

    /**
     * Dates the ticket's replies a minute apart, in the order they were written. Conversations are
     * sorted by the time a reply was written, and the clock of a virtual machine can be set back
     * between two of them.
     */
    private void oneMinuteApart() {
        int minutes = 0;
        for (Long id : jdbc.queryForList("select id from escalated_replies where ticket_id = ? order by id",
                Long.class, ticket.getId())) {
            jdbc.update("update escalated_replies set created_at = ? where id = ?",
                    Timestamp.from(ticket.getCreatedAt().plusSeconds(60L * ++minutes)), id);
        }
    }

    private Reply lastReply(Ticket on) {
        List<Reply> all = replies.findByTicketIdOrderByCreatedAtAsc(on.getId());
        assertThat(all).isNotEmpty();
        return all.get(all.size() - 1);
    }
}
