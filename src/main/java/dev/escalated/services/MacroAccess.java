package dev.escalated.services;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.Macro;
import dev.escalated.repositories.MacroRepository;
import dev.escalated.security.RoutePermissions;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which macros an agent may run, for the staff API and the pages: the active ones that are shared or
 * their own, and only with the permission each step needs when it is done by hand.
 */
@Service
public class MacroAccess {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MacroRepository macros;
    private final TicketStatuses statuses;

    public MacroAccess(MacroRepository macros, TicketStatuses statuses) {
        this.macros = macros;
        this.statuses = statuses;
    }

    /** The macro, if it is active and shared or {@code agentId}'s own; {@code agentId} may be null. */
    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED, readOnly = true)
    public Optional<Macro> find(Long macroId, Long agentId) {
        return macros.findById(macroId).filter(Macro::isActive)
                .filter(m -> m.isShared() || (agentId != null && agentId.equals(m.getCreatedByAgentId())));
    }

    /** The macro's steps under the shared admin page's names; empty when they cannot be read. */
    public List<Map<String, String>> steps(Macro macro) {
        try {
            List<Map<String, String>> commands = JSON.readValue(macro.getActions(), new TypeReference<>() {});
            for (var step : commands) {
                step.put("type", switch (step.get("type")) {
                    case "set_priority" -> "priority";
                    case "set_status" -> "status";
                    case "add_reply" -> "reply";
                    case "add_internal_note" -> "note";
                    default -> step.get("type");
                });
            }
            return commands;
        } catch (java.io.IOException | RuntimeException e) {
            return List.of();
        }
    }

    /** Whether {@code grants} cover every step (false when the steps cannot be read); null grants mean permissions are not enforced. */
    public boolean allows(Set<String> grants, Macro macro) {
        if (grants == null) {
            return true;
        }
        List<Map<String, String>> steps = steps(macro);
        return !steps.isEmpty() && steps.stream().allMatch(step -> grants.contains(permission(step)));
    }

    /** The permission a step from {@link #steps} needs. */
    public String permission(Map<String, String> step) {
        String value = step.get("value") == null ? "" : step.get("value");
        return switch (step.get("type")) {
            case "assign" -> "ticket.assign";
            case "reply" -> "reply.create";
            case "note" -> "reply.create_internal";
            case "status" -> RoutePermissions.CLOSING_STATUSES.contains(value.trim().toLowerCase(Locale.ROOT))
                    || statuses.custom(value).map(s -> "solved".equals(s.getCategory())).orElse(false)
                    ? "ticket.close" : "ticket.edit";
            default -> "ticket.edit";
        };
    }
}
