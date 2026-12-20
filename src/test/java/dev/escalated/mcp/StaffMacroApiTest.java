package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.escalated.models.Macro;
import dev.escalated.models.Ticket;
import dev.escalated.models.TicketPriority;
import dev.escalated.services.MacroService;
import dev.escalated.services.TicketService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** Staff API contract v1: POST /tickets/{reference}/macro. */
class StaffMacroApiTest extends McpTestBase {
    @Autowired private TicketService tickets;
    @Autowired private MacroService macros;

    @Test
    void answersAsTheStaffContractSays() throws Exception {
        Ticket ticket = tickets.create("Macro " + unique, "Body", "Casey", "casey-" + unique + "@example.test",
                TicketPriority.LOW, null);
        Macro shared = macros.create("Raise priority " + unique, null,
                "[{\"type\":\"priority\",\"value\":\"high\"}]", true, agent.getId());
        Macro hidden = macros.create("Private " + unique, null,
                "[{\"type\":\"priority\",\"value\":\"urgent\"}]", false, agent("other").getId());
        String bearer = "Bearer " + token(agent, "[\"agent\"]", null);
        String path = "/escalated/api/v1/tickets/" + ticket.getTicketNumber() + "/macro";

        apply(path, bearer, "{\"macro_id\":" + hidden.getId() + "}").andExpect(status().isNotFound());
        apply(path, bearer, "{\"macro_id\":2147483000}").andExpect(status().isNotFound());
        apply(path, bearer, "{}").andExpect(status().isUnprocessableEntity());
        apply(path, bearer, "{\"macro_id\":\"abc\"}").andExpect(status().isUnprocessableEntity());
        apply(path, bearer, "{\"macro_id\":1.5}").andExpect(status().isUnprocessableEntity());
        apply(path, bearer, "{\"macro_id\":" + shared.getId() + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Macro \"Raise priority " + unique + "\" applied."));
        assertThat(tickets.findByTicketNumber(ticket.getTicketNumber()).getPriority()).isEqualTo(TicketPriority.HIGH);
    }

    private ResultActions apply(String path, String bearer, String body) throws Exception {
        return mvc.perform(post(path).header("Authorization", bearer)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
