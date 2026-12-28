package dev.escalated.security;

import static dev.escalated.security.AccessTestSupport.staff;
import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.AgentProfile;
import dev.escalated.models.TwoFactor;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.TwoFactorRepository;
import dev.escalated.services.TwoFactorService;
import hostapp.HostApplication;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Two-factor with the tables in a schema that is not on the connection's search path. Started here,
 * not as a shared test context: the cache of those is full, and closing one drops its tables.
 */
class TwoFactorSchemaTest {

    @Test
    void codesWorkOnceInAnotherSchema() {
        try (ConfigurableApplicationContext app = new SpringApplicationBuilder(HostApplication.class)
                .profiles("test").run(
                        "--server.port=0",
                        "--spring.mail.host=localhost",
                        "--spring.jpa.properties.hibernate.default_schema=support_desk",
                        "--spring.jpa.properties.hibernate.hbm2ddl.create_namespaces=true",
                        "--escalated.two-factor.encryption-key=test-two-factor-key")) {
            codesWorkOnce(app.getBean(AgentProfileRepository.class), app.getBean(TwoFactorRepository.class),
                    app.getBean(TwoFactorService.class));
        }
    }

    private void codesWorkOnce(AgentProfileRepository agents, TwoFactorRepository enrolments,
                               TwoFactorService twoFactor) {
        AgentProfile agent = staff(agents, "agent", false, null);
        TwoFactorService.Setup setup = twoFactor.setup(agent);
        Matcher secret = Pattern.compile("secret=([A-Z2-7]+)").matcher(setup.qrUri());
        assertThat(secret.find()).isTrue();
        String code = twoFactor.codeAt(secret.group(1), Instant.now());
        assertThat(twoFactor.confirm(agent.getId(), code)).isPresent();

        TwoFactor enrolment = enrolments.findByAgentId(agent.getId()).orElseThrow();
        assertThat(twoFactor.verifyAndConsume(enrolment, code)).isFalse();
        String recovery = setup.recoveryCodes().get(0);
        assertThat(twoFactor.useRecoveryCode(enrolment, recovery)).isTrue();
        assertThat(twoFactor.useRecoveryCode(enrolment, recovery)).isFalse();

        twoFactor.disableOwn(agent.getId(), stored ->
                assertThat(twoFactor.useRecoveryCode(stored, setup.recoveryCodes().get(1))).isTrue());
        assertThat(enrolments.findByAgentId(agent.getId())).isEmpty();
    }
}
