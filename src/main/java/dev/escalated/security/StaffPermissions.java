package dev.escalated.security;

import java.util.Set;
import org.springframework.security.core.Authentication;

/** Host grants for staff REST and MCP while built-in roles are off. */
@FunctionalInterface
public interface StaffPermissions {
    Set<String> permissionsOf(Authentication principal);
}
