package dev.escalated.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "escalated_inbound_receipts")
public class InboundReceipt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "delivery_key", nullable = false, unique = true, length = 64)
    private String deliveryKey;

    @Column(length = 32)
    private String outcome;
    @Column(name = "ticket_id")
    private Long ticketId;
    @Column(name = "reply_id")
    private Long replyId;
    @Column(length = 64)
    private String reason;
    @Column(name = "internal_note", nullable = false)
    private boolean internalNote;

    protected InboundReceipt() {}

    public InboundReceipt(String deliveryKey) {
        this.deliveryKey = deliveryKey;
    }

    public void complete(String outcome, Long ticketId, Long replyId, String reason, boolean internalNote) {
        this.outcome = outcome;
        this.ticketId = ticketId;
        this.replyId = replyId;
        this.reason = reason;
        this.internalNote = internalNote;
    }

    public String getOutcome() { return outcome; }
    public Long getTicketId() { return ticketId; }
    public Long getReplyId() { return replyId; }
    public String getReason() { return reason; }
    public boolean isInternalNote() { return internalNote; }
}
