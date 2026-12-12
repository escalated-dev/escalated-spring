package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.escalated.services.email.SenderAuthentication.Result;
import dev.escalated.services.email.SenderAuthentication.Verdict;
import dev.escalated.services.email.inbound.InboundMessage;
import dev.escalated.services.email.inbound.MailgunInboundParser;
import dev.escalated.services.email.inbound.PostmarkInboundParser;
import dev.escalated.services.email.inbound.SESInboundParser;
import dev.escalated.services.email.inbound.SnsTestSigning;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Sender authentication: RFC 8601 parsing, the SES verdicts, and the fail-closed trust rule. */
class SenderAuthenticationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String GOOGLE_RESULTS = "mx.google.com; dkim=pass header.i=@example.com header.s=s1 header.b=abc; "
            + "spf=pass (google.com: domain of dana@example.com designates 192.0.2.1 as permitted sender) "
            + "smtp.mailfrom=dana@example.com; dmarc=pass (p=REJECT sp=REJECT dis=NONE) header.from=example.com";

    private static Function<String, String> verdicts(Map<String, String> statuses) {
        return statuses::get;
    }

    @Test
    void parsesAnAuthenticationResultsHeader() {
        Result result = SenderAuthentication.fromAuthenticationResults(GOOGLE_RESULTS);

        assertThat(result).isEqualTo(new Result(SenderAuthentication.SOURCE_HEADER, "mx.google.com", "pass", "example.com",
                "pass", List.of("example.com"), "pass", "example.com"));
    }

    @Test
    void passesWhenDmarcPassesForTheFromDomain() {
        Result result = SenderAuthentication.fromAuthenticationResults(GOOGLE_RESULTS);

        assertThat(SenderAuthentication.passes(result, "example.com", List.of("mx.google.com"))).isTrue();
        assertThat(SenderAuthentication.passes(result, "other.test", List.of("mx.google.com"))).isFalse();
    }

    static Stream<Arguments> alignment() {
        return Stream.of(
                Arguments.of("both aligned", "mx.test; spf=pass smtp.mailfrom=bounce.example.com; dkim=pass header.d=example.com; dmarc=none", true),
                Arguments.of("dkim for another domain", "mx.test; spf=pass smtp.mailfrom=example.com; dkim=pass header.d=esp.test; dmarc=none", false),
                Arguments.of("spf for another domain", "mx.test; spf=pass smtp.mailfrom=esp.test; dkim=pass header.d=example.com", false),
                Arguments.of("spf softfail", "mx.test; spf=softfail smtp.mailfrom=example.com; dkim=pass header.d=example.com", false),
                Arguments.of("no dkim", "mx.test; spf=pass smtp.mailfrom=example.com", false),
                Arguments.of("dmarc fail", "mx.test; spf=fail smtp.mailfrom=example.com; dkim=fail header.d=example.com; "
                        + "dmarc=fail header.from=example.com", false),
                Arguments.of("one of two signatures passes", "mx.test; dkim=fail header.d=esp.test; dkim=pass header.d=example.com; "
                        + "spf=pass smtp.mailfrom=example.com", true),
                Arguments.of("look-alike domain", "mx.test; spf=pass smtp.mailfrom=notexample.com; dkim=pass header.d=notexample.com", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("alignment")
    void passesWithoutDmarcOnlyWhenSpfAndDkimBothPassAligned(String name, String header, boolean passes) {
        Result result = SenderAuthentication.fromAuthenticationResults(header);

        assertThat(SenderAuthentication.passes(result, "example.com", List.of("mx.test"))).isEqualTo(passes);
    }

    @Test
    void failsClosedWithoutResults() {
        assertThat(SenderAuthentication.evaluate(null, "example.com", List.of("mx.google.com"))).isEqualTo(Verdict.FAIL);
        assertThat(SenderAuthentication.evaluate(null, "example.com", List.of())).isEqualTo(Verdict.NOT_CONFIGURED);
        assertThat(SenderAuthentication.fromAuthenticationResults("")).isNull();
    }

    @Test
    void trustsAnAuthenticationResultsHeaderOnlyFromAConfiguredAuthservId() {
        Result result = SenderAuthentication.fromAuthenticationResults(GOOGLE_RESULTS);

        // No list: nothing says the header is our own server's, so it never passes.
        assertThat(SenderAuthentication.evaluate(result, "example.com", List.of())).isEqualTo(Verdict.NOT_CONFIGURED);
        assertThat(SenderAuthentication.passes(result, "example.com", List.of())).isFalse();
        // Listed, but this header names another server.
        assertThat(SenderAuthentication.evaluate(result, "example.com", List.of("mx.example.net"))).isEqualTo(Verdict.FAIL);
        assertThat(SenderAuthentication.evaluate(result, "example.com", List.of("mx.example.net", "mx.google.com")))
                .isEqualTo(Verdict.PASS);
    }

    @Test
    void usesSesVerdictsWithoutATrustedAuthservId() {
        Result pass = SenderAuthentication.fromSesReceipt(verdicts(Map.of("dmarcVerdict", "PASS")), "dana@example.com", List.of());
        Result fail = SenderAuthentication.fromSesReceipt(verdicts(Map.of("dmarcVerdict", "FAIL")), "dana@example.com", List.of());

        assertThat(SenderAuthentication.evaluate(pass, "example.com", List.of())).isEqualTo(Verdict.PASS);
        assertThat(SenderAuthentication.evaluate(fail, "example.com", List.of())).isEqualTo(Verdict.FAIL);
        assertThat(SenderAuthentication.fromSesReceipt(verdicts(Map.of()), "dana@example.com", List.of())).isNull();
    }

    @Test
    void readsSesReceiptVerdicts() {
        Result result = SenderAuthentication.fromSesReceipt(
                verdicts(Map.of("spfVerdict", "PASS", "dkimVerdict", "PASS", "dmarcVerdict", "FAIL")),
                "bounce@example.com", List.of("v=1; a=rsa-sha256; d=example.com; s=s1; b=abc"));

        assertThat(result).isEqualTo(new Result(SenderAuthentication.SOURCE_SES, null, "pass", "example.com", "pass",
                List.of("example.com"), "fail", null));
        assertThat(SenderAuthentication.passes(result, "example.com", List.of())).isTrue();
    }

    @Test
    void doesNotGuessTheSesDkimDomainWhenSeveralSignaturesArePresent() {
        Result result = SenderAuthentication.fromSesReceipt(
                verdicts(Map.of("spfVerdict", "PASS", "dkimVerdict", "PASS", "dmarcVerdict", "GRAY")),
                "bounce@example.com", List.of("v=1; d=example.com; b=a", "v=1; d=esp.test; b=b"));

        assertThat(result.dkimDomains()).isEmpty();
        assertThat(SenderAuthentication.passes(result, "example.com", List.of())).isFalse();
    }

    @Test
    void trustsOnlyTheFirstAuthenticationResultsHeaderInEachParser() throws Exception {
        String forged = "attacker.test; dmarc=pass header.from=example.com";
        String real = "mx.receiver.test; dmarc=fail header.from=example.com";

        InboundMessage postmark = new PostmarkInboundParser().parse(Map.of(
                "FromFull", Map.of("Email", "dana@example.com"),
                "ToFull", List.of(Map.of("Email", "support@d.test")),
                "Subject", "x", "TextBody", "x",
                "Headers", List.of(Map.of("Name", "Authentication-Results", "Value", real),
                        Map.of("Name", "Authentication-Results", "Value", forged))));

        InboundMessage mailgun = new MailgunInboundParser().parse(Map.of(
                "from", "dana@example.com", "recipient", "support@d.test", "subject", "x", "body-plain", "x",
                "message-headers", JSON.writeValueAsString(List.of(
                        List.of("Authentication-Results", real), List.of("Authentication-Results", forged)))));

        for (InboundMessage message : List.of(postmark, mailgun)) {
            assertThat(message.authentication().dmarc()).isEqualTo("fail");
            assertThat(message.authentication().authservId()).isEqualTo("mx.receiver.test");
        }
    }

    @Test
    void readsSesVerdictsFromANotificationAndIgnoresHeadersInsideTheMessage() throws Exception {
        String message = JSON.writeValueAsString(Map.of(
                "mail", Map.of(
                        "source", "dana@example.com",
                        "destination", List.of("support@d.test"),
                        "headers", List.of(Map.of("name", "Authentication-Results",
                                "value", "attacker.test; dmarc=pass header.from=example.com")),
                        "commonHeaders", Map.of("from", List.of("dana@example.com"), "to", List.of("support@d.test"),
                                "subject", "x")),
                "receipt", Map.of(
                        "spfVerdict", Map.of("status", "PASS"),
                        "dkimVerdict", Map.of("status", "FAIL"),
                        "dmarcVerdict", Map.of("status", "FAIL"))));

        InboundMessage parsed = new SESInboundParser(SnsTestSigning.verifier())
                .parse(SnsTestSigning.sign(SnsTestSigning.notification(message)));

        Result result = parsed.authentication();
        assertThat(result.source()).isEqualTo(SenderAuthentication.SOURCE_SES);
        assertThat(result.dmarc()).isEqualTo("fail");
        assertThat(result.dkim()).isEqualTo("fail");
        assertThat(result.spf()).isEqualTo("pass");
        assertThat(SenderAuthentication.evaluate(result, "example.com", List.of())).isEqualTo(Verdict.FAIL);
    }

    @Test
    void ignoresCommentsAndReadsTheDomainOfAnAddress() {
        assertThat(SenderAuthentication.stripComments("a (b (c) d) e")).isEqualTo("a  e");
        assertThat(SenderAuthentication.domainOf("<Dana@Example.COM.>")).isEqualTo("example.com");
        assertThat(SenderAuthentication.aligned("mail.example.com", "example.com")).isTrue();
        assertThat(SenderAuthentication.aligned("notexample.com", "example.com")).isFalse();
    }
}
