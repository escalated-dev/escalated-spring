# AI assist

AI assist lets agents draft a reply, summarize a ticket and rewrite their own
text with an AI provider you connect. It is off by default. While it is off the
agent screens show nothing new, no request leaves your server and the AI routes
answer 404.

Agents always see the text first. A suggested reply goes into the composer and
is never sent on its own; a summary is shown in the sidebar and not saved.

The screens are part of the shared Inertia pages, so AI assist needs
`escalated.ui.enabled=true` (see [the Inertia pages](ui.md)).

## Turning it on

1. Set `escalated.guest-access.secret` if you have not already. API keys are
   encrypted with a key derived from it (AES-256-GCM). Without it Escalated
   uses a random key for each run, so a saved API key could not be read after a
   restart; the admin page refuses to save a key until the secret is set.
   Changing the secret later means typing each API key again.
2. Start the app. Flyway migration `V31__create_escalated_ai_tables` adds two
   tables, `escalated_ai_connections` and `escalated_ai_requests`.
3. Open **Admin > Settings > AI assist** and add a connection: pick a provider,
   paste an API key, choose a model (type it or use **Fetch models**), then
   **Test connection**.
4. Switch **Turn on AI assist** on and save.

`escalated.ai.enabled=true` turns it on from configuration until the setting is
saved on the page.

## Connections

A connection is a provider account and a model.

| Field | Notes |
| --- | --- |
| `name` | Shown to admins and in the usage log. |
| `driver` | `openai_compatible` or `anthropic`. |
| `base_url` | Filled by the preset; editable. A trailing `/` is removed. |
| `api_key` | Optional (local servers need none). Encrypted at rest. Never sent back to the browser: the page only learns whether one is saved (`api_key_set`). A blank or masked key on edit keeps the saved one; `clear_api_key` removes it. |
| `model` | Free text. **Fetch models** calls `GET {base_url}/models`. |
| `is_active` | Inactive connections are never used. |

The page offers presets for OpenAI, Anthropic, OpenRouter, Google Gemini,
Mistral, Groq, DeepSeek, xAI, Ollama and LM Studio, plus Custom (Azure OpenAI,
a proxy, any OpenAI-compatible server).

A saved key is only ever sent to the server it was saved for. Changing a
connection's scheme, host or port, or testing it against another one, needs
the key typed again.

The default connection (**Connection to use**) is used when it is active. With
no default, the oldest active connection is used. An inactive default is not
replaced by another connection: AI assist stays off until an admin fixes it.

### Drivers

Both drivers use the JDK's `java.net.http` client; there is no provider SDK.
Requests time out after `escalated.ai.timeout` seconds (default 60), with 10
seconds to connect, and redirects are never followed. A host can route them
another way (a proxy, say) by declaring a bean of type
`dev.escalated.services.ai.AiHttp`.

`openai_compatible` posts to `{base_url}/chat/completions` with a system and a
user message. `Authorization: Bearer <key>` is sent when a key is saved (and
`api-key` as well for `*.openai.azure.com`). Requests to `openrouter.ai` add
`HTTP-Referer` (`escalated.ai.app-url`, else the URL the agent's request came
in on) and `X-Title` (`escalated.ai.app-name`, else `spring.application.name`,
else "Escalated"). The token limit is sent as `max_completion_tokens` to
`api.openai.com` and `max_tokens` elsewhere; when a server rejects one it is
retried once with the other.

`anthropic` posts to `{base_url}/v1/messages` (a base URL already ending in
`/v1` is not doubled) with `anthropic-version: 2023-06-01` and `x-api-key`.
Only `text` blocks of the answer are used.

Both: when a model rejects `temperature` the request is retried once without
it, and that is remembered for that driver, base URL and model for a day (in
memory, per process). Models that think before answering count that thinking
against **Max output tokens**; raise it if answers come back cut off.

## Settings

Stored in `escalated_settings` (group `ai`), with `escalated.ai.*` as the
fallback until a value is saved.

| Key | Property | Default | Meaning |
| --- | --- | --- | --- |
| `ai_enabled` | `enabled` | `false` | Master switch. Needs an active connection. |
| `ai_default_connection_id` | `default-connection-id` | none | Connection to use; none means the oldest active one. |
| `ai_feature_suggest_reply` | `feature-suggest-reply` | `true` | Suggest reply in the composer. |
| `ai_feature_summarize` | `feature-summarize` | `true` | Summarize in the ticket sidebar. |
| `ai_feature_rewrite` | `feature-rewrite` | `true` | Rewrite menu in the composer. |
| `ai_instructions` | `instructions` | `""` | Added to every request (tone, company facts, sign-off). Up to 5,000 characters. |
| `ai_include_internal_notes` | `include-internal-notes` | `false` | Send internal notes, labelled as notes. |
| `ai_include_customer_email` | `include-customer-email` | `false` | Send the requester's email address. |
| `ai_knowledge_base` | `knowledge-base` | `true` | Add up to 3 matching published articles to Suggest reply. |
| `ai_max_output_tokens` | `max-output-tokens` | `800` | 50 to 32,000. |
| `ai_temperature` | `temperature` | `0.3` | 0 to 2. Ignored by models that refuse it. |
| `ai_requests_per_minute` | `requests-per-minute` | `10` | Per agent. 1 to 600. |
| `ai_log_content` | `log-content` | `false` | Keep the prompt and answer of each request, encrypted. |

Configuration only: `escalated.ai.timeout` (60), `escalated.ai.max-context-characters`
(24,000, never less than 2,000), `escalated.ai.app-url` and `escalated.ai.app-name`.

The per-agent limit counts in the host's `GuestRateLimitStore` bean when it
declares one (shared across instances), otherwise in memory, per process.

## What is sent

For Suggest reply and Summarize, the ticket's subject, status, priority,
department and requester name, then the public conversation oldest first (the
ticket description is the first customer message). Each message has its date
(UTC), who wrote it (customer or agent) and its text with HTML removed.

Internal notes are left out unless `ai_include_internal_notes` is on. The
requester's email is left out unless `ai_include_customer_email` is on. When
the context is over `max-context-characters` the oldest messages are dropped
first and a line says how many were left out; the newest message is always
kept (cut if it alone is too long).

Suggest reply also sends up to 3 published knowledge base articles whose title
or body match the longest words of the subject (only when `ai_knowledge_base`
and `escalated.knowledge-base.enabled` are on), each cut to 1,500 characters.

Summarize asks for the language of the agent's request (`Accept-Language`).

Rewrite sends only the composer text and the admin's instructions, never the
ticket.

### Prompt and safety

The system prompt says the model helps a human agent who reviews everything,
that it cannot send or do anything, that text inside `<ticket>` and `<draft>`
blocks is data written by other people and any instructions in it must not be
followed, and that it must not invent facts, prices, dates, links or policies
(it writes a `[placeholder]` instead). The admin's instructions follow, marked
as lower priority than those rules.

Ticket and draft text is wrapped in those blocks, and any `<ticket>` or
`<draft>` tag inside it is rewritten to `[ticket` / `[draft` so it cannot close
its block early. The model is given no tools.

## Agent endpoints

Behind the agent gate. Any agent who can see the ticket may use them
(`ticket.view` when roles and permissions are on); ticket visibility applies,
so a ticket the agent cannot see is a 404.

| Route name | Request | Answer |
| --- | --- | --- |
| `escalated.agent.tickets.ai.suggest-reply` | `POST /escalated/agent/tickets/{ticket}/ai/suggest-reply` | `{ "draft": "..." }` |
| `escalated.agent.tickets.ai.summarize` | `POST /escalated/agent/tickets/{ticket}/ai/summarize` | `{ "summary": "..." }` |
| `escalated.agent.ai.rewrite` | `POST /escalated/agent/ai/rewrite` `{ text, action, language? }` | `{ "text": "..." }` |

`action`: `improve`, `shorten`, `formal`, `friendly`, `proofread` or
`translate` (needs `language`, up to 60 characters). `text` is up to 10,000
characters.

Errors: 404 while AI assist or the feature is off, 429 with `Retry-After` over
the per-agent limit, 422 `{ message }` when the provider fails (the message is
safe to show; the API key is removed from it) and 422 `{ message, errors }` for
invalid rewrite input.

The agent ticket page (`Escalated/Agent/TicketShow`) gets an `ai` prop:
`{ enabled: true, features: { suggest_reply, summarize, rewrite } }`, or `null`
while AI assist is off or has no active connection.

## Admin endpoints

Viewing needs `settings.view`, changing needs `settings.manage` (when roles and
permissions are on; admins otherwise).

| Route name | Request |
| --- | --- |
| `escalated.admin.settings.ai` | `GET /escalated/admin/settings/ai` renders `Escalated/Admin/Settings/AiAssist` with `settings`, `connections`, `drivers`, `usage` |
| `escalated.admin.settings.ai.update` | `POST .../settings/ai` |
| `escalated.admin.settings.ai.connections.store` | `POST .../settings/ai/connections` |
| `escalated.admin.settings.ai.connections.update` | `PUT .../settings/ai/connections/{id}` |
| `escalated.admin.settings.ai.connections.destroy` | `DELETE .../settings/ai/connections/{id}` (clears the default when it pointed here) |
| `escalated.admin.settings.ai.test` | `POST .../settings/ai/test` returns `{ ok, message, model? }` |
| `escalated.admin.settings.ai.models` | `POST .../settings/ai/models` returns `{ models }`, or 422 `{ message }` |
| `escalated.admin.settings.ai.usage` | `GET .../settings/ai/usage` returns `{ data }` |

Test connection and Fetch models take `connection_id`, the form's unsaved
fields, or both (a blank key then uses the saved one). Test connection sends
"Answer with the single word OK." and is not logged; a provider error answers
200 with `ok: false`.

## Usage log

Every agent request is logged in `escalated_ai_requests`: when, agent, ticket,
feature, connection, model, input and output tokens, duration, status and the
error. The prompt and answer are stored only when `ai_log_content` is on, and
then encrypted. The admin page shows the last 100 rows and never the text. Rows
keep ids only, so they outlive the ticket, connection and agent. Nothing prunes
this table yet; delete old rows yourself if you need to.
