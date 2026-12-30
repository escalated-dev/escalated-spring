package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.models.Macro;
import dev.escalated.repositories.MacroRepository;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MacroAccessTest {

    @Test
    void theMacroThatWasCheckedIsTheOneThatRuns() {
        MacroRepository macros = mock(MacroRepository.class);
        TicketService tickets = mock(TicketService.class);
        // Edited between the first and the second time it is read.
        when(macros.findById(1L)).thenReturn(
                Optional.of(macro("[{\"type\":\"add_tag\",\"value\":\"checked\"}]")),
                Optional.of(macro("[{\"type\":\"add_reply\",\"value\":\"not checked\"}]")));
        MacroAccess access = new MacroAccess(macros, mock(TicketStatuses.class),
                new MacroService(macros, tickets, new ObjectMapper()));

        assertThat(access.apply(1L, 5L, Set.of("ticket.edit"), 7L, "agent@example.com")).isTrue();

        verify(tickets).addTag(7L, "checked");
        verify(tickets, never()).addReply(anyLong(), any(), any(), any(), any(), anyBoolean());
    }

    private static Macro macro(String actions) {
        Macro macro = new Macro();
        macro.setActive(true);
        macro.setShared(true);
        macro.setActions(actions);
        return macro;
    }
}
