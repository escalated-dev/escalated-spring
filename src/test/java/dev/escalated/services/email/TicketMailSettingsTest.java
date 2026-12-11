package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.SettingsService;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TicketMailSettingsTest {

    private SettingsService store;
    private EscalatedProperties properties;
    private TicketMailSettings settings;

    @BeforeEach
    void setUp() {
        store = mock(SettingsService.class);
        properties = new EscalatedProperties();
        settings = new TicketMailSettings(store, properties);
        when(store.get(TicketMailSettings.NOTIFY_AGENTS)).thenReturn(Optional.empty());
        when(store.get(TicketMailSettings.NOTIFY_REQUESTERS)).thenReturn(Optional.empty());
    }

    @Test
    void bothSwitchesAreOffByDefault() {
        assertThat(settings.notifyAgents()).isFalse();
        assertThat(settings.notifyRequesters()).isFalse();
    }

    @Test
    void configurationIsTheFallback() {
        properties.getEmail().setNotifyAgentsByEmail(true);
        properties.getEmail().setNotifyRequestersByEmail(true);

        assertThat(settings.notifyAgents()).isTrue();
        assertThat(settings.notifyRequesters()).isTrue();
    }

    @Test
    void aSavedSettingWinsOverConfiguration() {
        properties.getEmail().setNotifyAgentsByEmail(true);
        when(store.get(TicketMailSettings.NOTIFY_AGENTS)).thenReturn(Optional.of("0"));
        when(store.get(TicketMailSettings.NOTIFY_REQUESTERS)).thenReturn(Optional.of("true"));

        assertThat(settings.notifyAgents()).isFalse();
        assertThat(settings.notifyRequesters()).isTrue();
    }

    @Test
    void aBlankOrUnreadableSettingFallsBackToConfiguration() {
        properties.getEmail().setNotifyAgentsByEmail(true);
        when(store.get(TicketMailSettings.NOTIFY_AGENTS)).thenReturn(Optional.of(" "));
        when(store.get(TicketMailSettings.NOTIFY_REQUESTERS)).thenThrow(new IllegalStateException("no table"));

        assertThat(settings.notifyAgents()).isTrue();
        assertThat(settings.notifyRequesters()).isFalse();
    }

    @Test
    void savesOneOrZeroInTheEmailGroup() {
        settings.save(TicketMailSettings.NOTIFY_AGENTS, true);
        settings.save(TicketMailSettings.NOTIFY_REQUESTERS, false);

        verify(store).set(TicketMailSettings.NOTIFY_AGENTS, "1", "email");
        verify(store).set(TicketMailSettings.NOTIFY_REQUESTERS, "0", "email");
    }

    @Test
    void parsesPostedAndStoredValues() {
        assertThat(TicketMailSettings.parse(Boolean.TRUE)).isTrue();
        assertThat(TicketMailSettings.parse(1)).isTrue();
        assertThat(TicketMailSettings.parse("on")).isTrue();
        assertThat(TicketMailSettings.parse("FALSE")).isFalse();
        assertThat(TicketMailSettings.parse("")).isFalse();
        assertThat(TicketMailSettings.parse(null)).isNull();
        assertThat(TicketMailSettings.parse("maybe")).isNull();
    }
}
