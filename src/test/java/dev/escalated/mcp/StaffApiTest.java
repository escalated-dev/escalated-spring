package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.Test;

class StaffApiTest extends McpTestBase {
    @Test
    void createsStaffTicketAndRejectsDeleteAfterLosingAdminAccess() throws Exception {
        agent.setAdmin(true);
        agent = agents.save(agent);
        String bearer = "Bearer " + token(agent, "*", null);
        String path = "/escalated/api/v1/tickets";
        var payload = Map.of("subject", "Parcel", "description", "A missing package", "external_reference", unique);
        var response = mvc.perform(post(path).header("Authorization", bearer).contentType("application/json")
                        .content(JSON.writeValueAsBytes(payload)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var data = JSON.readTree(response.getContentAsByteArray()).path("data");
        assertThat(data.path("external_reference").asText()).isEqualTo(unique);
        assertThat(data.has("guest_access_token")).isFalse();
        assertThat(data.path("reference").asText()).isNotBlank();
        agent.setAdmin(false);
        agents.save(agent);
        mvc.perform(delete(path + "/" + data.path("reference").asText()).header("Authorization", bearer))
                .andExpect(status().isForbidden());
    }
}
