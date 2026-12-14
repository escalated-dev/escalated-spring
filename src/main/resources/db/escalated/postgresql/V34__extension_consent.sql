ALTER TABLE escalated_api_tokens ADD COLUMN extension_id VARCHAR(32);

CREATE TABLE escalated_extension_codes (
    digest VARCHAR(64) PRIMARY KEY,
    agent_id BIGINT NOT NULL,
    redirect_uri VARCHAR(128) NOT NULL,
    challenge VARCHAR(43) NOT NULL,
    extension_id VARCHAR(32) NOT NULL,
    client_name VARCHAR(128) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used BOOLEAN NOT NULL DEFAULT FALSE,
    issued_token_id BIGINT
);

CREATE INDEX escalated_extension_expiry ON escalated_extension_codes (expires_at);
