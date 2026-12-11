package dev.escalated.mcp;

import dev.escalated.models.AgentProfile;
import org.springframework.security.core.Authentication;

/** Who a call runs as: the agent who owns the token. */
public record McpCaller(Authentication authentication, AgentProfile agent) {

    /** The agent's display name, or their email. */
    public String displayName() {
        return agent.getName() != null && !agent.getName().isBlank() ? agent.getName() : agent.getEmail();
    }
}
