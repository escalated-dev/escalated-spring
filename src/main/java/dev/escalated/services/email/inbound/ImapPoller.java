package dev.escalated.services.email.inbound;

import dev.escalated.services.email.SenderAuthentication;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.search.FlagTerm;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** One opt-in batch. The host schedules polls and supplies the mailbox credentials. */
@Service
public class ImapPoller {
    private static final Logger LOG = LoggerFactory.getLogger(ImapPoller.class);
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private final InboundEmailService inbound;

    public ImapPoller(InboundEmailService inbound) {
        this.inbound = inbound;
    }

    @FunctionalInterface
    public interface AttachmentStore {
        /** Use an idempotent key because setting the seen flag can fail after storage. */
        void save(InboundMessage message, InboundEmailService.ProcessResult result) throws IOException;
    }

    public record Batch(int completed, int leftUnread) {}

    public Batch poll(String host, int port, String username, String password, String mailbox,
                      int limit, AttachmentStore attachments) throws MessagingException {
        if (host == null || host.isBlank() || username == null || username.isBlank()
                || password == null || password.isEmpty() || mailbox == null || mailbox.isBlank()
                || port < 1 || port > 65535 || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Provide mailbox credentials, port and a batch size of 1 to 100");
        }
        var config = new Properties();
        config.setProperty("mail.imaps.ssl.checkserveridentity", "true");
        config.setProperty("mail.imaps.peek", "true");
        config.setProperty("mail.imaps.connectiontimeout", "15000");
        config.setProperty("mail.imaps.timeout", "30000");
        config.setProperty("mail.imaps.writetimeout", "30000");
        try (var store = Session.getInstance(config).getStore("imaps")) {
            store.connect(host, port, username, password);
            var folder = store.getFolder(mailbox);
            folder.open(Folder.READ_WRITE);
            try {
                if (!(folder instanceof UIDFolder uids) || uids.getUIDValidity() <= 0) {
                    throw new MessagingException("Missing IMAP UIDVALIDITY");
                }
                long validity = uids.getUIDValidity();
                var messages = folder.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false));
                int count = Math.min(limit, messages.length);
                int completed = 0;
                for (int i = 0; i < count; i++) {
                    Message message = messages[i];
                    long uid = uids.getUID(message);
                    if (uid > 0 && deliver(message, identity(host, port, username, mailbox, validity, uid), attachments)) {
                        completed++;
                    }
                }
                return new Batch(completed, count - completed);
            } finally {
                folder.close(false);
            }
        }
    }

    boolean deliver(Message mail, String fallback, AttachmentStore attachments) {
        try {
            InboundMessage message = parse(mail, fallback);
            var result = inbound.process(message);
            if (!message.attachments().isEmpty()
                    && (result.outcome() == InboundEmailService.Outcome.CREATED_NEW
                    || result.outcome() == InboundEmailService.Outcome.REPLIED_TO_EXISTING)) {
                if (attachments == null) {
                    throw new IOException("Missing IMAP attachment store");
                }
                attachments.save(message, result);
            }
            mail.setFlag(Flags.Flag.SEEN, true);
            return true;
        } catch (IOException | MessagingException | RuntimeException failure) {
            LOG.warn("Left IMAP message {} unread ({})", mail.getMessageNumber(), failure.getClass().getSimpleName());
            return false;
        }
    }

    static String identity(String host, int port, String username, String mailbox, long validity, long uid) {
        String value = String.join("\0", host.toLowerCase(Locale.ROOT), Integer.toString(port), username,
                mailbox, Long.toString(validity), Long.toString(uid));
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return "<imap-" + HexFormat.of().formatHex(hash) + "@escalated.local>";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static InboundMessage parse(Message mail, String fallback) throws MessagingException, IOException {
        if (mail.getSize() > MAX_BYTES) throw new IOException("Message too large");
        var from = mail.getFrom();
        if (from == null || from.length != 1 || !(from[0] instanceof InternetAddress sender)) {
            throw new MessagingException("Expected one sender");
        }
        sender.validate();
        var recipients = mail.getRecipients(Message.RecipientType.TO);
        String to = recipients != null && recipients.length > 0 && recipients[0] instanceof InternetAddress first
                ? first.getAddress() : "";
        var headers = new LinkedHashMap<String, String>();
        var ordered = new ArrayList<Map.Entry<String, String>>();
        var fields = mail.getAllHeaders();
        while (fields.hasMoreElements()) {
            var field = fields.nextElement();
            String key = field.getName().toLowerCase(Locale.ROOT);
            String value = MimeUtility.unfold(field.getValue());
            ordered.add(Map.entry(field.getName(), value));
            if (key.equals("to") || key.equals("delivered-to") || key.equals("x-original-to")) {
                headers.merge(key, value, (a, b) -> a + ", " + b);
            } else {
                headers.putIfAbsent(key, value);
            }
        }
        String id = headers.getOrDefault("message-id", "").strip();
        Body body = new Body();
        body.read(mail, 0);
        return new InboundMessage(sender.getAddress(), sender.getPersonal(), to, mail.getSubject(),
                body.text, body.html, id.isEmpty() ? fallback : id, headers.get("in-reply-to"),
                headers.get("references"), headers, body.attachments, SenderAuthentication.fromOrderedHeaders(ordered));
    }

    private static class Body {
        String text;
        String html;
        int remaining = MAX_BYTES;
        int parts;
        final List<InboundAttachment> attachments = new ArrayList<>();

        void read(Part part, int depth) throws IOException, MessagingException {
            if (depth > 10 || ++parts > 100) throw new IOException("Too many MIME parts");
            if (part.isMimeType("multipart/*")) {
                var multi = (Multipart) part.getContent();
                for (int i = 0; i < multi.getCount(); i++) read(multi.getBodyPart(i), depth + 1);
                return;
            }
            byte[] bytes;
            try (var stream = part.getInputStream()) {
                bytes = stream.readNBytes(remaining + 1);
            }
            remaining -= bytes.length;
            if (remaining < 0) throw new IOException("Decoded message too large");
            var type = new ContentType(part.getContentType());
            if (part.getFileName() != null || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())) {
                attachments.add(new InboundAttachment(part.getFileName(), type.getBaseType(),
                        (long) bytes.length, bytes, null));
            } else if (part.isMimeType("text/plain") || part.isMimeType("text/html")) {
                String charset = type.getParameter("charset");
                String value = new String(bytes, charset == null ? StandardCharsets.UTF_8
                        : Charset.forName(MimeUtility.javaCharset(charset)));
                if (part.isMimeType("text/plain") && text == null) text = value;
                if (part.isMimeType("text/html") && html == null) html = value;
            }
        }
    }
}
