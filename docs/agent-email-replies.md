# Agent reply by email

Staff can answer a ticket email from their own mailbox. The reply posts on
the ticket as them, and the requester is emailed as for a reply typed in the
app. Off by default.

## Turning it on

```yaml
escalated:
  email:
    domain: support.example.com
    inbound-secret: a-long-random-value
    agent-replies:
      enabled: true
```

`domain` is the domain your inbound provider receives mail for. The inbound
secret signs the reply addresses and guards the webhook, so without it no
agent address is issued, and the options are left off the Settings page with
a note saying why (the page's `agent_replies_notice` prop).

Every option can be set in configuration or on **Admin > Settings**; a value
saved there wins over configuration. Once the page has been saved, changing
the configuration has no effect until the setting is changed back on the page.

| Setting key | Configuration key (`escalated.email.`) | Default |
|---|---|---|
| `agent_replies_enabled` | `agent-replies.enabled` | `false` |
| `agent_replies_require_authentication` | `agent-replies.require-authentication` | `true` |
| `agent_replies_allowed_domains` | `agent-replies.allowed-domains` | empty (any domain) |
| `agent_replies_notify_on_rejection` | `agent-replies.notify-on-rejection` | `true` |
| `agent_replies_trusted_authserv_ids` | `agent-replies.trusted-authserv-ids` | empty (no header trusted) |
| `reopen_on_requester_reply` | `reopen-on-reply.requester` | `always` |
| `reopen_on_agent_reply` | `reopen-on-reply.agent` | `never` |
| `strip_quoted_requester_replies` | `strip-quoted-requester-replies` | `false` |

The reopen values are `always` (resolved or closed), `resolved_only` and
`never`. An unknown value falls back to the default. Lists are comma
separated on the Settings page and YAML lists in configuration.

## What changes in outgoing mail

Ticket email is sent only while it is turned on (see [ticket email](ticket-email.md)).
While agent replies are on, every ticket email sent to a staff member who is
not the ticket's requester carries a Reply-To bound to that person:

```
reply+{ticketId}.a{agentProfileId}.{mac}@{domain}
mac = first 16 hex characters of HMAC-SHA256("{ticketId}|{agentProfileId}|agent", inbound-secret)
```

The id is the staff member's `AgentProfile` id. The requester, and staff who
are the requester, keep the ticket's Reply-To (`reply+{ticketId}.{hmac8}@{domain}`),
unchanged. With the option off, every email keeps exactly the Reply-To it had
before. `EmailService.replyToFor(ticketId, recipient)` makes the choice.

Emails also start with a marker line, `##- Reply above this line -##`, and
staff copies add: "Reply to this email to answer the customer, or start with
#note for an internal note." The marker is added only while agent replies or
requester stripping are on. Both lines are English: ticket email is not
translated yet.

## What happens to an incoming reply

A message whose recipient, `To`, `Delivered-To` or `X-Original-To` has the
agent address shape is handled here and never opens a ticket. An automatic
reply (`Auto-Submitted` other than `no`, `Precedence: bulk`, `junk` or
`auto_reply`, `X-Autoreply`, `X-Autorespond`) is ignored first, with outcome
`ignored` and no notice. Then, in order:

| Check | Rejection reason | Notice |
|---|---|---|
| The address MAC verifies | `invalid_address` | no |
| The `AgentProfile` it names exists | `unknown_user` | no |
| The ticket it names exists | `ticket_not_found` | yes |
| `From` equals the profile's email (case-insensitive) | `sender_mismatch` | yes |
| The profile is active, is an agent or admin, and may reply on the ticket (department visibility applies; with roles and permissions enforced, `reply.create`, or `reply.create_internal` for a note) | `no_access` | yes |
| The `From` domain is in the allowed domains, when the list is set | `domain_not_allowed` | yes |
| Sender authentication passes, when required | `not_authenticated`, or `authentication_not_configured` for header results with no trusted authserv-id set | yes |
| Text is left after the quoted history is cut | `empty_body` | yes |

Identity comes from the signed address. `From` and sender authentication only
confirm it.

Migration V33 adds delivery receipts. Spring stores a hash of the normalized
sender and Message-ID together with the outcome and record IDs in the same
transaction as the ticket or reply. Retries return the saved result without
repeating attachment downloads or rejection notices. Messages with no ID
are handled independently. A failed transaction leaves the delivery retryable.

For rejected messages the webhook answers `{"outcome": "rejected", "reason": "..."}`
and the rejection is logged as a warning with the ticket and profile ids. The
notice goes to the email stored on the profile, never to the `From` address,
at most three per person per hour, and only while notices are on. It is
marked `Auto-Submitted: auto-generated` and has no Reply-To, so answering it
cannot post anything. It links to the ticket, except for `no_access`.

The hourly count is kept in memory, per process, by `AgentReplyNoticeLimiter`.
Several instances each count on their own.

An accepted reply is posted with `TicketService.addReply` as the profile
(author type `agent`), so the reply event fires and the requester is emailed
as usual. Provider-hosted attachments are returned as
`pendingAttachmentDownloads` in the webhook response, as for requester
replies. The ticket's status then follows `reopen_on_agent_reply` (default
`never`).

### Internal notes

If the first non-empty line of the reply is `#note` (on its own, any case),
that line is removed and the rest is saved as an internal note. Notes email
no customer and never reopen the ticket. The webhook response then carries
`"internalNote": true`.

### An agent writing to the ticket's address

A staff member who replies to the ticket's own Reply-To (for example a copy
they received before the option was on) gets the behaviour from before: the
message opens a new ticket. Only the agent address posts.

## Sender authentication

The rule: DMARC passes for the `From` domain, or SPF and DKIM both pass for
domains aligned with it. "Aligned" is taken as the `From` domain itself or a
subdomain of it (DMARC's relaxed mode without the public suffix list).

Which results count:

- **SES receipt verdicts** count when the SNS notification's signature
  verifies (SignatureVersion 1 or 2, with the signing certificate fetched only
  from `https://sns.<region>.amazonaws.com`). An unsigned or altered
  notification is still taken as mail, but without its verdicts, so an agent
  reply in it is rejected as `authentication_not_configured`.
- **An `Authentication-Results` header** (Postmark, Mailgun) counts only
  when its authserv-id, the name at the start of the header, is listed in the
  trusted authserv-ids. Only the first such header on the message is read.
  With the list empty no header counts: while authentication is required,
  those replies are rejected as `authentication_not_configured` and the agent
  is told an administrator has to finish the setup.

This fails closed on purpose. A provider that does not add an
`Authentication-Results` header of its own passes on the headers that came
with the message, so the first one can be one the sender wrote, saying
`dmarc=pass`.

| Adapter | Source |
|---|---|
| SES | The receipt verdicts in the SNS notification (`receipt.spfVerdict`, `dkimVerdict`, `dmarcVerdict`). The SPF domain is the envelope sender (`mail.source`); a DKIM domain is known only when the message has exactly one `DKIM-Signature`, so in practice SES replies pass on DMARC. |
| Postmark | The first `Authentication-Results` in the payload's `Headers` list. |
| Mailgun | The first `Authentication-Results` in `message-headers`. |

### Setting up sender checks

- **SES:** works as it is, using the verdicts in the receipt. If a
  notification arrives with no SPF, DKIM or DMARC verdict at all, the reply
  is rejected as `authentication_not_configured`.
- **Postmark and Mailgun:** they may not add an `Authentication-Results`
  header that can be trusted. Postmark's documented inbound payload has
  `Received-SPF` and SpamAssassin headers but no `Authentication-Results`;
  Mailgun documents `X-Mailgun-Spf` and `X-Mailgun-Dkim-Check-Result` only
  when spam marking is on, and Escalated does not read those. Either put a
  receiving mail server of your own in front that writes
  `Authentication-Results` and list its authserv-id, or keep authentication
  required and take agent replies through SES. Turning
  `require-authentication` off leaves the signed address and the `From` check
  as the only protection.

## Quoted history

An agent's emailed reply is always cut at the quoted message. A requester's
is cut when `strip_quoted_requester_replies` is on; new tickets are never cut,
so a forwarded message keeps its history.

The cut is made at the first of:

1. the marker line (any line between `##-` and `-##`, so every language works);
2. `-----Original Message-----`;
3. `On <date>, <name> wrote:`, also wrapped over two or three lines or quoted with `>`;
4. Outlook's `From:` line followed within four lines by `Sent:` or `Date:`, with the `____` rule above it.

Items 2 to 4 are also recognised in German, French, Spanish, Dutch and
Italian. HTML-only replies are cut at Gmail's `gmail_quote`, Apple Mail's
`blockquote type="cite"`, Outlook's `divRplyFwdMsg` / `appendonsend` or
border-top header block, or text matching the lines above; markup above the
cut is kept. If nothing is left above the cut, a requester's reply is kept
whole and an agent's is rejected (`empty_body`).

The HTML kept above the cut is stored as it arrives, as requester replies
already were.
