-- The MCP server (docs/mcp.md). Additive: existing rows keep NULL in both columns.
-- escalated_api_tokens.kind: NULL for staff API tokens, 'mcp' for the tokens agents make on the
-- "Connect an AI assistant" page, which work only on the MCP endpoint.
-- escalated_replies.metadata: a JSON object the application writes; replies and notes made through
-- MCP carry {"source":"mcp"}.
-- The PostgreSQL edition is db/escalated/postgresql/V32__mcp_tokens_and_reply_source.sql: change them together.

ALTER TABLE escalated_api_tokens ADD COLUMN kind VARCHAR(32) NULL;
ALTER TABLE escalated_replies ADD COLUMN metadata TEXT NULL;
