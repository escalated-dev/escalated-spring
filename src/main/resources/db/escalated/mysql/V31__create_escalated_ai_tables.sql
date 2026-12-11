-- AI assist (docs/ai-assist.md): the provider connections an admin adds and the usage log.
-- Additive: nothing reads these tables while AI assist is off. api_key, prompt and response hold
-- values the application seals (AES-256-GCM), never plain text. The usage log has ids only and no
-- foreign keys, so a row outlives the ticket, the connection and the agent it names.
-- The PostgreSQL edition is db/escalated/postgresql/V31__create_escalated_ai_tables.sql: change them together.

CREATE TABLE escalated_ai_connections (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    driver VARCHAR(32) NOT NULL,
    base_url VARCHAR(500) NOT NULL,
    api_key TEXT NULL,
    model VARCHAR(200) NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE escalated_ai_requests (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    agent_id BIGINT NULL,
    ticket_id BIGINT NULL,
    ai_connection_id BIGINT NULL,
    feature VARCHAR(32) NOT NULL,
    model VARCHAR(200) NULL,
    input_tokens INT NULL,
    output_tokens INT NULL,
    duration_ms INT NULL,
    status VARCHAR(16) NOT NULL,
    error VARCHAR(500) NULL,
    prompt TEXT NULL,
    response TEXT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_escalated_ai_requests_created ON escalated_ai_requests (created_at);
