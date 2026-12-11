package dev.escalated.services.ai;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.services.GuestAccessKeys;
import org.junit.jupiter.api.Test;

/** API keys and logged prompts are sealed with AES-256-GCM under a key from the configured secret. */
class AiSecretsTest {

    private static AiSecrets secrets(String secret) {
        EscalatedProperties properties = new EscalatedProperties();
        properties.getGuestAccess().setSecret(secret);
        return new AiSecrets(new GuestAccessKeys(properties));
    }

    @Test
    void sealsAndOpensWithTheSameSecretOnly() {
        AiSecrets secrets = secrets("one-secret");
        String sealed = secrets.seal("sk-live-123");

        assertThat(sealed).doesNotContain("sk-live-123");
        assertThat(secrets.seal("sk-live-123")).isNotEqualTo(sealed);
        assertThat(secrets.open(sealed)).isEqualTo("sk-live-123");
        assertThat(secrets("one-secret").open(sealed)).isEqualTo("sk-live-123");
        assertThat(secrets("another-secret").open(sealed)).isNull();
        assertThat(secrets.open("not sealed")).isNull();
        assertThat(secrets.open(null)).isNull();
        assertThat(secrets.durable()).isTrue();
    }

    @Test
    void isNotDurableWithoutAConfiguredSecret() {
        assertThat(secrets(null).durable()).isFalse();
        assertThat(secrets(" ").durable()).isFalse();
    }
}
