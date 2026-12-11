package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.services.email.MessageIdUtil.AgentReplyTarget;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The agent Reply-To, {@code reply+{ticketId}.a{userId}.{mac16}@domain}, as escalated-laravel's. */
class AgentReplyToTest {

    private static String hmacHex(String data, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        StringBuilder hex = new StringBuilder();
        for (byte b : mac.doFinal(data.getBytes(StandardCharsets.UTF_8))) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    @Test
    void buildsAnAgentReplyToBoundToTheTicketAndTheUser() throws Exception {
        String address = MessageIdUtil.buildAgentReplyTo(42, "7", "secret", "support.example.com");
        String expectedMac = hmacHex("42|7|agent", "secret").substring(0, 16);

        assertThat(address).isEqualTo("reply+42.a7." + expectedMac + "@support.example.com");
        assertThat(MessageIdUtil.verifyAgentReplyTo(address, "secret")).contains(new AgentReplyTarget(42, "7"));
        assertThat(MessageIdUtil.isAgentReplyTo(address)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"9b2f3c1e-2d4a-4b8e-9f00-1a2b3c4d5e6f", "01HZX3M4N5P6Q7R8S9T0VWXYZA"})
    void acceptsUuidAndUlidUserIdsAndKeepsTheirSpelling(String userId) {
        String address = MessageIdUtil.buildAgentReplyTo(5, userId, "secret", "d.test");

        assertThat(MessageIdUtil.verifyAgentReplyTo(address, "secret")).contains(new AgentReplyTarget(5, userId));
    }

    @Test
    void refusesAUserIdThatCannotBeWrittenIntoAnAddress() {
        assertThat(MessageIdUtil.buildAgentReplyTo(5, "a.b@c", "secret", "d.test")).isNull();
        assertThat(MessageIdUtil.buildAgentReplyTo(5, null, "secret", "d.test")).isNull();
    }

    @Test
    void rejectsATamperedOrRepointedAgentReplyTo() {
        String address = MessageIdUtil.buildAgentReplyTo(42, "7", "secret", "d.test");
        String local = address.substring(0, address.indexOf('@'));
        String mac = local.substring(local.length() - 16);

        assertThat(MessageIdUtil.verifyAgentReplyTo("reply+42.a8." + mac + "@d.test", "secret")).isEmpty();
        assertThat(MessageIdUtil.verifyAgentReplyTo("reply+43.a7." + mac + "@d.test", "secret")).isEmpty();
        assertThat(MessageIdUtil.verifyAgentReplyTo("reply+42.a7.0000000000000000@d.test", "secret")).isEmpty();
        assertThat(MessageIdUtil.verifyAgentReplyTo(address, "other-secret")).isEmpty();
        assertThat(MessageIdUtil.verifyAgentReplyTo(address, "")).isEmpty();
        // Shortened MACs are not accepted.
        assertThat(MessageIdUtil.verifyAgentReplyTo("reply+42.a7." + mac.substring(0, 8) + "@d.test", "secret")).isEmpty();
    }

    @Test
    void acceptsAnUpperCasedMacAsSomeServersChangeCase() {
        String address = MessageIdUtil.buildAgentReplyTo(42, "7", "secret", "d.test");

        assertThat(MessageIdUtil.verifyAgentReplyTo(address.toUpperCase(Locale.ROOT), "secret"))
                .contains(new AgentReplyTarget(42, "7"));
    }

    @Test
    void keepsTheRequesterFormatAndTheAgentFormatApart() {
        String requester = MessageIdUtil.buildReplyTo(42, "secret", "d.test");
        String agent = MessageIdUtil.buildAgentReplyTo(42, "7", "secret", "d.test");

        assertThat(MessageIdUtil.isAgentReplyTo(requester)).isFalse();
        assertThat(MessageIdUtil.verifyAgentReplyTo(requester, "secret")).isEmpty();
        assertThat(MessageIdUtil.verifyReplyTo(agent, "secret")).isEmpty();
        assertThat(MessageIdUtil.verifyReplyTo(requester, "secret")).contains(42L);
    }
}
