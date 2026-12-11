# Ticket email

Escalated can email agents and requesters about ticket activity. Both kinds are off by default, so an install that upgrades sends no new email until an admin switches them on.

## Switching it on

| Setting (Admin > Settings > Email) | Property fallback | Default |
|---|---|---|
| `notify_agents_by_email` | `escalated.email.notify-agents-by-email` (`ESCALATED_EMAIL_NOTIFY_AGENTS_BY_EMAIL`) | off |
| `notify_requesters_by_email` | `escalated.email.notify-requesters-by-email` (`ESCALATED_EMAIL_NOTIFY_REQUESTERS_BY_EMAIL`) | off |

A saved setting wins over the property. The email settings page receives the current values as the `notifyAgentsByEmail` and `notifyRequestersByEmail` props and saves the `notify_agents_by_email` and `notify_requesters_by_email` fields when the form posts them; a form that leaves them out does not change them. They are stored in `escalated_settings` (group `email`) as `1` or `0`.

Mail goes through the host's `JavaMailSender` (`spring.mail.*`).

```properties
escalated.email.notify-agents-by-email=true
escalated.email.notify-requesters-by-email=true
# Optional: the From address (else the mail session's mail.from)
escalated.email.from-address=support@yourapp.com
# Optional: this install's public URL, for the ticket links
escalated.email.app-url=https://support.yourapp.com
```

## Who gets what

| Event | Requesters (`notify_requesters_by_email`) | Agents (`notify_agents_by_email`) |
|---|---|---|
| Ticket created | the requester | the assignee, when the ticket starts assigned |
| Public reply by an agent or the system | the requester | the assignee (unless they wrote it) and followers |
| Public reply by the customer | nobody | the assignee and followers (on an unassigned ticket, followers only) |
| Ticket assigned | nobody | the new assignee, unless they assigned it to themselves |
| Status changed (resolved, closed and reopened included) | the requester | followers |

- These are escalated-laravel's recipients, kept the same in every backend. An unassigned ticket emails no agent until someone is assigned or follows it.
- The requester is the ticket's requester email (the guest's email on a guest ticket).
- Agents are agent profiles: the assignee and the followers (a follower's user id is their agent profile id). Only active agents and admins are emailed, and with ticket visibility restricted (`escalated.visibility=department` or account scoping), only about tickets they may see.
- Nobody is emailed about their own action. The actor is matched by email address.
- Internal notes are never emailed. Live chat tickets are not emailed while the chat is live. Imported tickets and replies are not emailed.
- Each person gets a message of their own; nobody sees the other recipients. A failed delivery is logged and the others are still sent.
- Mail is worked out after the change has committed and sent on Spring's task executor (`@Async`), so a slow mail server does not hold a request open.

## Threading and Reply-To

Every email carries the ticket's threading headers, so mail clients keep a ticket in one thread:

- the new-ticket email has `Message-ID: <ticket-{id}@{domain}>`, the thread root;
- a reply email has `Message-ID: <ticket-{id}-reply-{replyId}@{domain}>`;
- every email after the first has `In-Reply-To` and `References` set to the root.

Emails that carry nobody's words (new ticket, assignment, status, system replies) are marked `Auto-Submitted: auto-generated`, so out-of-office responders do not answer them. Every email also carries `X-Escalated-Ticket-Id`.

With `escalated.email.inbound-secret` set, each email's Reply-To is the signed `reply+{id}.{hmac8}@{domain}` address that [inbound email](inbound-email.md) matches replies by. The domain is `escalated.email.domain`. Point that domain's inbound mail at your inbound provider so replies reach the webhook. `EmailService.replyToFor(ticketId, recipient)` builds it for each recipient. While [agent reply by email](agent-email-replies.md) is on, a staff recipient who is not the requester gets an address bound to them instead, so their reply posts as them; everyone else keeps the ticket's address.

## Content and links

Subjects follow escalated-laravel: `[ESC-000042] New Ticket: ...`, `Re: [ESC-000042] ...`, `[ESC-000042] Ticket Assigned to You` and `[ESC-000042] Status Updated: Resolved`. Each email has a plain-text and an HTML part (template `email/ticket-notification`). Ticket descriptions and replies are reduced to plain text and escaped in the HTML part, so no markup from a ticket reaches an email as markup.

With `escalated.email.app-url` set and the UI on (`escalated.ui.enabled=true`), each email links to the ticket: agents to the agent ticket page, the requester to the customer ticket page. Otherwise the link is left out.
