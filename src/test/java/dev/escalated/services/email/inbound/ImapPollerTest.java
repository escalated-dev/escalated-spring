package dev.escalated.services.email.inbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.mail.Flags;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class ImapPollerTest {
    private MimeMessage mail(String extra, String body) throws Exception {
        String raw = "From: Reader <reader@example.test>\r\nTo: support@example.test\r\n"
                + "Subject: =?UTF-8?Q?Caf=C3=A9?=\r\n" + extra + "\r\n" + body;
        return new MimeMessage(Session.getInstance(new Properties()),
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void routesBeforeAcknowledgingAndLeavesFailuresUnread() throws Exception {
        var service = mock(InboundEmailService.class);
        var mail = mail("Message-ID: <original@example.test>\r\nDelivered-To: reply+1.a2.0000000000000000@example.test\r\n",
                "Please help");
        var seen = new ArrayList<InboundMessage>();
        when(service.process(any())).thenAnswer(call -> {
            assertThat(mail.isSet(Flags.Flag.SEEN)).isFalse();
            seen.add(call.getArgument(0));
            if (seen.size() == 1) throw new IllegalStateException("failed write");
            return new InboundEmailService.ProcessResult(InboundEmailService.Outcome.REJECTED, null, null, List.of());
        });
        var poller = new ImapPoller(service);
        assertThat(poller.deliver(mail, "fallback", null)).isFalse();
        assertThat(mail.isSet(Flags.Flag.SEEN)).isFalse();
        assertThat(poller.deliver(mail, "fallback", null)).isTrue();
        assertThat(mail.isSet(Flags.Flag.SEEN)).isTrue();
        assertThat(seen.get(0).messageId()).isEqualTo("<original@example.test>");
        assertThat(seen.get(0).subject()).isEqualTo("Café");
        assertThat(seen.get(0).fromEmail()).isEqualTo("reader@example.test");
        assertThat(seen.get(0).headers().get("delivered-to")).contains("reply+1.");
    }

    @Test
    void scopesMissingIdsToMailboxAndUidValidityAndDecodesAttachments() throws Exception {
        var id = ImapPoller.identity("imap.test", 993, "staff", "INBOX", 12, 5);
        assertThat(id).isEqualTo(ImapPoller.identity("imap.test", 993, "staff", "INBOX", 12, 5))
                .isNotEqualTo(ImapPoller.identity("imap.test", 993, "staff", "INBOX", 13, 5))
                .isNotEqualTo(ImapPoller.identity("imap.test", 993, "staff", "other", 12, 5));
        var message = mail("Content-Type: multipart/mixed; boundary=x\r\n",
                "--x\r\nContent-Type: text/plain\r\n\r\nBody\r\n--x\r\nContent-Type: text/plain\r\n"
                + "Content-Disposition: attachment; filename=file.txt\r\nContent-Transfer-Encoding: base64\r\n\r\naGk=\r\n--x--\r\n");
        var parsed = ImapPoller.parse(message, id);
        assertThat(parsed.messageId()).isEqualTo(id);
        assertThat(parsed.bodyText()).isEqualTo("Body");
        assertThat(parsed.attachments().get(0).content()).isEqualTo("hi".getBytes(StandardCharsets.UTF_8));
    }
}
