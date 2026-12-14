CREATE TABLE escalated_inbound_receipts (
    id BIGSERIAL PRIMARY KEY,
    delivery_key VARCHAR(64) NOT NULL UNIQUE,
    outcome VARCHAR(32),
    ticket_id BIGINT,
    reply_id BIGINT,
    reason VARCHAR(64),
    internal_note BOOLEAN NOT NULL
);
