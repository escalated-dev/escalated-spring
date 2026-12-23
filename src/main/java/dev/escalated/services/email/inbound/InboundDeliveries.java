package dev.escalated.services.email.inbound;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.InboundReceipt;
import dev.escalated.repositories.InboundReceiptRepository;
import dev.escalated.services.email.inbound.InboundEmailService.Outcome;
import dev.escalated.services.email.inbound.InboundEmailService.ProcessResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class InboundDeliveries {
    private final InboundReceiptRepository receipts;
    private final TransactionTemplate transaction;

    public InboundDeliveries(InboundReceiptRepository receipts,
            @Qualifier(EscalatedTransactionManagers.ESCALATED) PlatformTransactionManager manager) {
        this.receipts = receipts;
        this.transaction = new TransactionTemplate(manager);
    }

    ProcessResult once(InboundMessage message, Supplier<ProcessResult> route) {
        if (message.messageId() == null || message.messageId().isBlank()) {
            return route.get();
        }
        String key = key(message);
        var previous = receipts.findByDeliveryKey(key);
        if (previous.isPresent()) {
            return replay(previous.get());
        }
        try {
            return transaction.execute(status -> {
                // The unique insert serializes workers before either can write a ticket.
                // If routing fails, the entire transaction rolls back, including the claim.
                InboundReceipt receipt = receipts.saveAndFlush(new InboundReceipt(key));
                ProcessResult result = route.get();
                receipt.complete(result.outcome().name(), result.ticketId(), result.replyId(),
                        result.reason(), result.internalNote());
                return result;
            });
        } catch (DataIntegrityViolationException conflict) {
            // Read outside the failed transaction. Propagate unrelated constraint failures.
            return receipts.findByDeliveryKey(key).map(this::replay).orElseThrow(() -> conflict);
        }
    }

    private ProcessResult replay(InboundReceipt receipt) {
        return new ProcessResult(Outcome.valueOf(receipt.getOutcome()), receipt.getTicketId(),
                receipt.getReplyId(), List.of(), receipt.getReason(), receipt.isInternalNote(), true);
    }

    private static String key(InboundMessage message) {
        String sender = message.fromEmail() == null ? "" : message.fromEmail().strip().toLowerCase(Locale.ROOT);
        String identity = sender + "\0" + message.messageId().strip();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
