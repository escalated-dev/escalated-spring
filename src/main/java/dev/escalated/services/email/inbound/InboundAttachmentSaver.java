package dev.escalated.services.email.inbound;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.Attachment;
import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import dev.escalated.repositories.AttachmentRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.UploadRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Saves the attachments an inbound message carries itself (the bytes, not a download URL) on
 * the ticket or reply processing created, through the host's {@link AttachmentStorage} bean.
 * Each file follows the upload rules imports use: at most
 * {@code escalated.imports.attachment-max-kb} (default 10240 KB), an allowed extension with the
 * type taken from it, and no markup. Files that break a rule are skipped and logged; with no
 * storage bean the files are dropped and a warning is logged. The message is already delivered,
 * so nothing here fails the webhook.
 */
@Service
public class InboundAttachmentSaver {

    private static final Logger log = LoggerFactory.getLogger(InboundAttachmentSaver.class);

    private final ObjectProvider<AttachmentStorage> storage;
    private final AttachmentRepository attachments;
    private final TicketRepository tickets;
    private final ReplyRepository replies;
    private final EscalatedProperties properties;

    public InboundAttachmentSaver(ObjectProvider<AttachmentStorage> storage, AttachmentRepository attachments,
                                  TicketRepository tickets, ReplyRepository replies,
                                  EscalatedProperties properties) {
        this.storage = storage;
        this.attachments = attachments;
        this.tickets = tickets;
        this.replies = replies;
        this.properties = properties;
    }

    /** Saves the message's attachments; returns how many were saved. */
    public int save(InboundMessage message, InboundEmailService.ProcessResult result) {
        long withContent = message.attachments().stream().filter(a -> a.content() != null).count();
        if (withContent == 0 || result.ticketId() == null
                || !(result.outcome() == InboundEmailService.Outcome.CREATED_NEW
                || (result.outcome() == InboundEmailService.Outcome.REPLIED_TO_EXISTING
                && result.replyId() != null))) {
            return 0;
        }
        AttachmentStorage store = storage.getIfAvailable();
        if (store == null) {
            log.warn("[InboundAttachmentSaver] Dropped {} attachment(s) of inbound mail: no AttachmentStorage bean"
                    + " is configured", withContent);
            return 0;
        }
        try {
            Ticket ticket = tickets.findById(result.ticketId()).orElse(null);
            Reply reply = result.replyId() == null ? null : replies.findById(result.replyId()).orElse(null);
            if (ticket == null) {
                return 0;
            }
            long limitKb = properties.getImports() == null ? 10240 : properties.getImports().getAttachmentMaxKb();
            int saved = 0;
            for (InboundAttachment file : message.attachments()) {
                byte[] bytes = file.content();
                if (bytes == null) {
                    continue;
                }
                String name = UploadRules.filename(file.name());
                String mimeType = UploadRules.TYPES.get(UploadRules.extension(name));
                if (bytes.length == 0 || (limitKb > 0 && bytes.length > limitKb * 1024) || mimeType == null
                        || UploadRules.isMarkup(bytes)) {
                    continue;
                }
                Attachment attachment = new Attachment();
                attachment.setTicket(ticket);
                attachment.setReply(reply);
                attachment.setFileName(name);
                attachment.setFilePath(store.put(name, bytes, mimeType));
                attachment.setFileSize((long) bytes.length);
                attachment.setMimeType(mimeType);
                attachments.save(attachment);
                saved++;
            }
            if (saved < withContent) {
                log.warn("[InboundAttachmentSaver] Skipped {} attachment(s) of inbound mail on ticket {}: empty,"
                        + " over {} KB, a type uploads do not accept, or markup", withContent - saved, ticket.getId(),
                        limitKb);
            }
            return saved;
        } catch (RuntimeException e) {
            log.warn("[InboundAttachmentSaver] Could not save the attachments of inbound mail on ticket {}: {}",
                    result.ticketId(), e.getMessage());
            return 0;
        }
    }
}
