package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.escalated.security.StaffPermissions;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@Import(HostStaffPermissionsTest.Config.class)
@TestPropertySource(properties = "test.host.staff-permissions=true")
class HostStaffPermissionsTest extends McpTestBase {
    @TestConfiguration
    @ConditionalOnProperty(name = "test.host.staff-permissions", havingValue = "true")
    static class Config {
        @Bean
        StaffPermissions permissions() {
            return principal -> Set.of("ticket.edit");
        }
    }

    @Test
    void deniesListingWithoutViewWhenRolesAreOff() throws Exception {
        String cli = (String) apiTokens.createToken("cli", agent.getId(), "*", null).get("plainTextToken");
        mvc.perform(get("/escalated/api/agent/tickets").header("Authorization", "Bearer " + cli))
                .andExpect(status().isForbidden());
    }

    @Test
    void checksVersionedStaffReadsAndCloseWhenRolesAreOff() throws Exception {
        String bearer = "Bearer " + token(agent, "*", null);
        mvc.perform(get("/escalated/api/v1/tickets").header("Authorization", bearer))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/escalated/api/v1/tickets/ESC-123/status").header("Authorization", bearer)
                        .contentType("application/json").content("{\"status\":\"closed\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void checksAssignmentBeforeExecutingTheTool() throws Exception {
        enable();
        assertThat(failure("update_ticket", Map.of("reference", "ESC-123", "assign_to_me", true)))
                .contains("ticket.assign");
    }
}
