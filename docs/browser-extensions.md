# Browser extensions

Apply Flyway V34 for your database before enabling the UI. This adds extension IDs to API tokens and a table of hashed one-time codes. Keep the oldest code for at least the full 60-second validity window so that replay can revoke a token. Older rows can be pruned separately.

Use GET /escalated/api/v1/meta to discover the connect URL. Use a trusted public host and configure proxy forwarding at the application boundary. With the UI disabled the URL is null and exchange is unavailable.

The session user must have agent access. A valid Chrome identity callback and an S256 challenge lead to a confirmation page under /escalated/agent/connect-extension. Preserve the return URL through host sign-in and keep session CSRF protection enabled. The extension exchanges the resulting code at POST /escalated/api/v1/auth/exchange. Only the token hash is persisted. An agent can disconnect from /escalated/agent/browser-extensions or a client can send its bearer token to POST /escalated/api/v1/auth/revoke.

Requests are limited by client IP. Exchange accepts 10 calls per minute. Supply a shared GuestRateLimitStore when running multiple instances.
