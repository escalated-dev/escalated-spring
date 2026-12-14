package dev.escalated.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
    void checksAssignmentBeforeExecutingTheTool() throws Exception {
        enable();
        assertThat(failure("update_ticket", Map.of("reference", "ESC-123", "assign_to_me", true)))
                .contains("ticket.assign");
    }
}
