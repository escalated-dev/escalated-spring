package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.SettingsService;
import dev.escalated.services.email.InboundEmailSettings.ReplyKind;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Each reply-by-email option: the saved setting first, then {@code escalated.email.*}, then the default. */
class InboundEmailSettingsTest {

    private final Map<String, String> saved = new HashMap<>();
    private EscalatedProperties properties;
    private InboundEmailSettings settings;

    @BeforeEach
    void setUp() {
        SettingsService store = mock(SettingsService.class);
        when(store.get(anyString())).thenAnswer(inv -> Optional.ofNullable(saved.get(inv.<String>getArgument(0))));
        properties = new EscalatedProperties();
        settings = new InboundEmailSettings(store, properties);
    }

    @Test
    void theDefaultsChangeNothing() {
        assertThat(settings.agentRepliesEnabled()).isFalse();
        assertThat(settings.agentRepliesActive()).isFalse();
        assertThat(settings.agentRepliesRequireAuthentication()).isTrue();
        assertThat(settings.agentRepliesNotifyOnRejection()).isTrue();
        assertThat(settings.agentRepliesAllowedDomains()).isEmpty();
        assertThat(settings.trustedAuthservIds()).isEmpty();
        assertThat(settings.reopenOnReply(ReplyKind.REQUESTER)).isEqualTo("always");
        assertThat(settings.reopenOnReply(ReplyKind.AGENT)).isEqualTo("never");
        assertThat(settings.stripQuotedRequesterReplies()).isFalse();
        assertThat(settings.replyMarkerEnabled()).isFalse();
    }

    @Test
    void configurationIsTheFallback() {
        properties.getEmail().setInboundSecret("s3cret");
        properties.getEmail().getAgentReplies().setEnabled(true);
        properties.getEmail().getAgentReplies().setRequireAuthentication(false);
        properties.getEmail().getAgentReplies().setNotifyOnRejection(false);
        properties.getEmail().getAgentReplies().setAllowedDomains(List.of("Example.com", "@staff.example.com."));
        properties.getEmail().getAgentReplies().setTrustedAuthservIds(List.of("MX.Example.com"));
        properties.getEmail().getReopenOnReply().setRequester("resolved_only");
        properties.getEmail().getReopenOnReply().setAgent("always");
        properties.getEmail().setStripQuotedRequesterReplies(true);

        assertThat(settings.agentRepliesActive()).isTrue();
        assertThat(settings.agentRepliesRequireAuthentication()).isFalse();
        assertThat(settings.agentRepliesNotifyOnRejection()).isFalse();
        assertThat(settings.agentRepliesAllowedDomains()).containsExactly("example.com", "staff.example.com");
        assertThat(settings.trustedAuthservIds()).containsExactly("mx.example.com");
        assertThat(settings.reopenOnReply(ReplyKind.REQUESTER)).isEqualTo("resolved_only");
        assertThat(settings.reopenOnReply(ReplyKind.AGENT)).isEqualTo("always");
        assertThat(settings.stripQuotedRequesterReplies()).isTrue();
        assertThat(settings.replyMarkerEnabled()).isTrue();
    }

    @Test
    void aSavedSettingWinsOverConfiguration() {
        properties.getEmail().getAgentReplies().setEnabled(true);
        properties.getEmail().getAgentReplies().setAllowedDomains(List.of("example.com"));
        saved.put(InboundEmailSettings.AGENT_REPLIES_ENABLED, "0");
        saved.put(InboundEmailSettings.AGENT_REPLIES_REQUIRE_AUTHENTICATION, "0");
        saved.put(InboundEmailSettings.AGENT_REPLIES_ALLOWED_DOMAINS, "");
        saved.put(InboundEmailSettings.AGENT_REPLIES_TRUSTED_AUTHSERV_IDS, "mx.one.test, mx.two.test");
        saved.put(InboundEmailSettings.REOPEN_ON_REQUESTER_REPLY, "never");
        saved.put(InboundEmailSettings.REOPEN_ON_AGENT_REPLY, "resolved_only");

        assertThat(settings.agentRepliesEnabled()).isFalse();
        assertThat(settings.agentRepliesRequireAuthentication()).isFalse();
        assertThat(settings.agentRepliesAllowedDomains()).isEmpty();
        assertThat(settings.trustedAuthservIds()).containsExactly("mx.one.test", "mx.two.test");
        assertThat(settings.reopenOnReply(ReplyKind.REQUESTER)).isEqualTo("never");
        assertThat(settings.reopenOnReply(ReplyKind.AGENT)).isEqualTo("resolved_only");
    }

    @Test
    void anUnknownReopenValueFallsBackToConfigurationThenTheDefault() {
        properties.getEmail().getReopenOnReply().setRequester("sometimes");
        properties.getEmail().getReopenOnReply().setAgent(null);
        assertThat(settings.reopenOnReply(ReplyKind.REQUESTER)).isEqualTo("always");
        assertThat(settings.reopenOnReply(ReplyKind.AGENT)).isEqualTo("never");

        properties.getEmail().getReopenOnReply().setAgent("always");
        saved.put(InboundEmailSettings.REOPEN_ON_AGENT_REPLY, "bogus");
        assertThat(settings.reopenOnReply(ReplyKind.AGENT)).isEqualTo("always");
    }

    @Test
    void agentRepliesNeedTheInboundSecret() {
        saved.put(InboundEmailSettings.AGENT_REPLIES_ENABLED, "1");
        assertThat(settings.agentRepliesEnabled()).isTrue();
        assertThat(settings.agentRepliesActive()).isFalse();

        properties.getEmail().setInboundSecret("s3cret");
        assertThat(settings.agentRepliesActive()).isTrue();
    }

    @Test
    void parsesListsGivenAsTextOrAsAList() {
        assertThat(InboundEmailSettings.parseList("Example.com, staff.example.com;\nother.test  example.com"))
                .containsExactly("example.com", "staff.example.com", "other.test");
        assertThat(InboundEmailSettings.parseList(List.of(" @A.test ", ""))).containsExactly("a.test");
        assertThat(InboundEmailSettings.parseList(null)).isEmpty();
    }
}
