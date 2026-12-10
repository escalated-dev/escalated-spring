package dev.escalated.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.repositories.DepartmentRepository;
import dev.escalated.repositories.TagRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.repositories.WorkflowLogRepository;
import dev.escalated.repositories.WorkflowRepository;
import dev.escalated.services.SettingsService;
import dev.escalated.services.ValidationFailedException;
import dev.escalated.services.email.InboundEmailSettings;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The Replies by Email options on Escalated/Admin/Settings: offered only while an inbound secret
 * is set (otherwise the page shows {@code agent_replies_notice}), shown with the configured values
 * as fallback, validated and saved in the settings store.
 */
class AdminReplyByEmailSettingsTest {

    private final Map<String, String> saved = new HashMap<>();
    private final Map<String, String> groups = new HashMap<>();
    private EscalatedProperties properties;
    private AdminUiPages pages;

    @BeforeEach
    void setUp() {
        SettingsService store = mock(SettingsService.class);
        when(store.get(anyString())).thenAnswer(inv -> Optional.ofNullable(saved.get(inv.<String>getArgument(0))));
        when(store.getOrDefault(anyString(), anyString()))
                .thenAnswer(inv -> saved.getOrDefault(inv.<String>getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> {
            saved.put(inv.getArgument(0), inv.getArgument(1));
            groups.put(inv.getArgument(0), inv.getArgument(2));
            return null;
        }).when(store).set(anyString(), anyString(), anyString());

        properties = new EscalatedProperties();
        pages = new AdminUiPages(store, mock(DepartmentRepository.class), mock(TagRepository.class),
                mock(TicketRepository.class), mock(WorkflowLogRepository.class), mock(WorkflowRepository.class));
        pages.setReplySettings(new InboundEmailSettings(store, properties));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> values() {
        return (Map<String, Object>) pages.settings().get("settings");
    }

    @Test
    void withoutAnInboundSecretTheOptionsAreHiddenAndTheNoticeSaysWhy() {
        Map<String, Object> props = pages.settings();

        assertThat(props.get("supported_settings")).isEqualTo(AdminUiPages.SUPPORTED_SETTINGS);
        assertThat(values().keySet()).containsExactlyInAnyOrderElementsOf(AdminUiPages.SUPPORTED_SETTINGS);
        assertThat(props.get("agent_replies_notice")).isEqualTo(AdminUiPages.AGENT_REPLIES_NOTICE);

        // Nor are they saved.
        pages.saveSettings(UiInput.of(Map.of(InboundEmailSettings.AGENT_REPLIES_ENABLED, true)));
        assertThat(saved).doesNotContainKey(InboundEmailSettings.AGENT_REPLIES_ENABLED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void withAnInboundSecretTheOptionsAreOfferedWithTheirDefaults() {
        properties.getEmail().setInboundSecret("s3cret");

        Map<String, Object> props = pages.settings();

        assertThat((List<String>) props.get("supported_settings")).containsAll(InboundEmailSettings.AGENT_REPLY_KEYS)
                .containsAll(InboundEmailSettings.REPLY_HANDLING_KEYS);
        assertThat(props.get("agent_replies_notice")).isNull();
        assertThat(values()).containsEntry("agent_replies_enabled", false)
                .containsEntry("agent_replies_require_authentication", true)
                .containsEntry("agent_replies_allowed_domains", "")
                .containsEntry("agent_replies_notify_on_rejection", true)
                .containsEntry("agent_replies_trusted_authserv_ids", "")
                .containsEntry("reopen_on_requester_reply", "always")
                .containsEntry("reopen_on_agent_reply", "never")
                .containsEntry("strip_quoted_requester_replies", false);
    }

    @Test
    void savesTheOptionsInTheirOwnGroupAndShowsThemBack() {
        properties.getEmail().setInboundSecret("s3cret");

        pages.saveSettings(UiInput.of(Map.of(
                "agent_replies_enabled", true,
                "agent_replies_require_authentication", "0",
                "agent_replies_allowed_domains", "Example.com,  staff.example.com",
                "agent_replies_trusted_authserv_ids", "MX.Example.com",
                "reopen_on_agent_reply", "resolved_only",
                "strip_quoted_requester_replies", "1")));

        assertThat(saved).containsEntry("agent_replies_enabled", "1")
                .containsEntry("agent_replies_require_authentication", "0")
                .containsEntry("agent_replies_allowed_domains", "example.com, staff.example.com")
                .containsEntry("agent_replies_trusted_authserv_ids", "mx.example.com")
                .containsEntry("reopen_on_agent_reply", "resolved_only")
                .containsEntry("strip_quoted_requester_replies", "1");
        assertThat(groups.get("agent_replies_enabled")).isEqualTo(InboundEmailSettings.GROUP);
        assertThat(values()).containsEntry("agent_replies_enabled", true)
                .containsEntry("agent_replies_allowed_domains", "example.com, staff.example.com")
                .containsEntry("reopen_on_agent_reply", "resolved_only");
    }

    @Test
    void rejectsValuesTheOptionsCannotHoldAndSavesNothing() {
        properties.getEmail().setInboundSecret("s3cret");

        assertThatThrownBy(() -> pages.saveSettings(UiInput.of(Map.of(
                "agent_replies_enabled", "maybe",
                "reopen_on_requester_reply", "sometimes",
                "agent_replies_allowed_domains", "example.com, not a domain",
                "agent_replies_trusted_authserv_ids", "mx.example.com; bad/server"))))
                .isInstanceOfSatisfying(ValidationFailedException.class, e -> assertThat(e.getErrors()).containsOnlyKeys(
                        "agent_replies_enabled", "reopen_on_requester_reply", "agent_replies_allowed_domains",
                        "agent_replies_trusted_authserv_ids"));
        assertThat(saved).isEmpty();
    }
}
