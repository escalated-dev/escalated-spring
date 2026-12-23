# Inbound email

## Inbound email

Point your Postmark, Mailgun, or AWS SES (via SNS HTTP subscription) inbound webhook at:

```
POST /escalated/webhook/email/inbound?adapter=postmark
POST /escalated/webhook/email/inbound?adapter=mailgun
POST /escalated/webhook/email/inbound?adapter=ses
```

The adapter can be selected via the query parameter or the `X-Escalated-Adapter` header. Your provider must attach the shared secret as an `X-Escalated-Inbound-Secret` header, which is compared with `MessageDigest.isEqual` (timing-safe).

Because the webhook requires `escalated.email.inbound-secret`, outbound mail carries the signed `Reply-To` address (`reply+{id}.{hmac8}@domain`), and that address is the only thing that links an inbound message to an existing ticket. When the service is called without a secret configured, it falls back to the canonical `Message-ID` headers and subject-reference tags (e.g. `[ESC-00001]`).

A matched message becomes a reply only when its `From` address is the ticket's requester (compared case-insensitively). The reply is posted as the requester, never as whoever the `From` header names, and by default it reopens a resolved or closed ticket (`reopen_on_requester_reply`; quoted history is cut only when `strip_quoted_requester_replies` is on). Mail from anyone else, including an address that belongs to an agent, opens a new ticket of its own and leaves the matched ticket untouched. Staff answer by email only through the per-person address described in [agent reply by email](agent-email-replies.md), which is off by default. Unmatched messages with real content create a new ticket; SNS subscription confirmations and empty body+subject messages are skipped.

`From` can still be forged, so also have your inbound provider enforce SPF, DKIM and DMARC.

The parsed message keeps the provider's headers in `InboundMessage.headers()`. For Mailgun that is every header in its `message-headers` field (a repeated header keeps its first value, the one the receiving server added), plus `Message-ID`, `In-Reply-To` and `References` from the top-level fields.

Each parser also reads the sender authentication results into `InboundMessage.authentication()`: the SES receipt verdicts (only when the SNS message signature verifies), or the first `Authentication-Results` header for Postmark and Mailgun. Only agent replies use them; see [agent reply by email](agent-email-replies.md#sender-authentication).

The emails that carry the signed Reply-To are described in [ticket email](ticket-email.md).

See the [inbound email docs](https://docs.escalated.dev/inbound-email) for provider setup, the response shape, and a ready-to-paste curl test recipe.

## SES mail stored in S3

Set `ESCALATED_SES_TOPIC_ARN` to the expected SNS topic ARN. Stored mail requires a valid SNS signature for that topic.

For an SES receipt rule that stores raw MIME in S3, send its notifications to the
configured SNS topic. Restrict who can publish to that topic. Grant the reader
`s3:GetObject` only on the mail prefix. Use a dedicated bucket with no unrelated
files. The reader expects raw MIME and cannot decrypt SES client-side encryption.

Set `ESCALATED_SES_S3_BUCKET` to that exact bucket and `ESCALATED_SES_S3_REGION`
to its region. Use `ESCALATED_SES_S3_KEY`, `ESCALATED_SES_S3_SECRET` and optionally
`ESCALATED_SES_S3_SESSION_TOKEN`, or the standard `AWS_ACCESS_KEY_ID`,
`AWS_SECRET_ACCESS_KEY` and `AWS_SESSION_TOKEN`. Keep credentials outside source control.

Inline content takes precedence. With no bucket or a different bucket, the
adapter makes no S3 request and retains its previous behavior. For the configured
bucket, a failed, incomplete, empty or oversized read (over 40 MiB) returns HTTP
500 so SNS can retry before a ticket is created.

### SES attachments

Attachments in SES mail (stored in S3, or inline in an SNS notification) are
saved on the new ticket or reply through the host's `AttachmentStorage` bean,
under the rules imports use: at most `escalated.imports.attachment-max-kb` each
(default 10240 KB), an extension uploads accept (the stored type comes from the
extension) and no HTML or SVG content. A message keeps at most 100 attachments,
40 MiB in all. Skipped files are logged. Without an `AttachmentStorage` bean the
attachments are dropped and a warning is logged; the message is still delivered.

### Postmark attachments

Postmark sends each file of a message, inline images (those with a `ContentID`)
included, base64-encoded in the webhook's `Attachments`. They are saved on the new
ticket or reply through the host's `AttachmentStorage` bean under the same
per-file rules as SES attachments (size, extension, no markup). A file whose content is not valid base64 is skipped, not the
message. A redelivery of a message already handled (same `Message-ID` and sender)
saves nothing again. Without an `AttachmentStorage` bean the attachments are
dropped and a warning is logged; the message is still delivered.

Mailgun hosts its files behind URLs instead; those are returned as
`pendingAttachmentDownloads` for `AttachmentDownloader`, as before.
