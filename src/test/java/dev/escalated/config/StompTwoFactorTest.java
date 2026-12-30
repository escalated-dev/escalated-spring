package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.escalated.repositories.ChatSessionRepository;
import dev.escalated.security.EscalatedAuthorization;
import dev.escalated.security.StompAuthorization;
import dev.escalated.security.TwoFactorSession;
import dev.escalated.services.ApiTokenService;
import dev.escalated.services.TwoFactorService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** Two-factor on the STOMP endpoint: the mark noted at the handshake, checked on every staff frame. */
class StompTwoFactorTest {

    private static final String AGENT = "agent@example.com";

    private final EscalatedAuthorization authorization = mock(EscalatedAuthorization.class);
    private final TwoFactorService twoFactor = mock(TwoFactorService.class);
    private StompAuthorization stomp;

    @BeforeEach
    void setUp() {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(
                Map.of("authorization", authorization, "twoFactor", twoFactor));
        stomp = new StompAuthorization(beans.getBeanProvider(EscalatedAuthorization.class),
                beans.getBeanProvider(ApiTokenService.class), beans.getBeanProvider(ChatSessionRepository.class),
                beans.getBeanProvider(TwoFactorService.class));
        when(authorization.isAgent(any())).thenReturn(true);
        when(twoFactor.enabled()).thenReturn(true);
        when(twoFactor.confirmedFor(AGENT)).thenReturn(true);
    }

    private static Map<String, Object> handshake(String passedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (passedFor != null) {
            TwoFactorSession.markPassed(request, passedFor);
        }
        Map<String, Object> attributes = new HashMap<>();
        assertThat(new WebSocketConfig.TwoFactorMark()
                .beforeHandshake(new ServletServerHttpRequest(request), null, null, attributes)).isTrue();
        return attributes;
    }

    private void send(StompCommand command, String destination, Map<String, Object> session, String... authorities) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setDestination(destination);
        accessor.setSessionAttributes(session);
        accessor.setUser(UsernamePasswordAuthenticationToken.authenticated(AGENT, null,
                List.of(authorities).stream().map(SimpleGrantedAuthority::new).toList()));
        accessor.setLeaveMutable(true);
        Message<byte[]> message = MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
        assertThat(stomp.preSend(message, null)).isNotNull();
    }

    @Test
    void anEnrolledSessionThatHasNotPassedIsRefused() {
        for (Map<String, Object> session : List.of(handshake(null), handshake("someone-else@example.com"))) {
            assertThatThrownBy(() -> send(StompCommand.SUBSCRIBE, "/topic/chat-queue", session))
                    .isInstanceOf(MessageDeliveryException.class);
            assertThatThrownBy(() -> send(StompCommand.SEND, "/app/anything", session))
                    .isInstanceOf(MessageDeliveryException.class);
        }
    }

    @Test
    void aSessionThatPassedMaySubscribe() {
        send(StompCommand.SUBSCRIBE, "/topic/chat-queue", handshake(AGENT));
        send(StompCommand.SEND, "/app/anything", handshake(AGENT));
    }

    @Test
    void whileRequiredAnUnenrolledSessionIsRefused() {
        when(twoFactor.confirmedFor(AGENT)).thenReturn(false);
        send(StompCommand.SUBSCRIBE, "/topic/chat-queue", handshake(null));
        when(twoFactor.required()).thenReturn(true);
        assertThatThrownBy(() -> send(StompCommand.SUBSCRIBE, "/topic/chat-queue", handshake(null)))
                .isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    void anApiTokenAndASwitchedOffFeatureAreNotChallenged() {
        send(StompCommand.SUBSCRIBE, "/topic/chat-queue", handshake(null), EscalatedAuthorization.API_TOKEN_AUTHORITY);
        when(twoFactor.enabled()).thenReturn(false);
        send(StompCommand.SUBSCRIBE, "/topic/chat-queue", handshake(null));
    }
}
