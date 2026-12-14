# Poll an inbound mailbox

Inject `ImapPoller` into a scheduled task and call `poll(host, 993, user, password, "INBOX", 25, attachments)`. Supply an `ImapPoller.AttachmentStore` that validates and saves decoded files against the returned ticket or reply. Use an idempotent key based on the message ID and part index. A missing store leaves deliveries with files unread for retry.

Use a dedicated mailbox with verified implicit TLS. Keep credentials in the host secret store. The package never starts a worker or reads a mailbox at startup. Run one poll at a time per mailbox with a batch size from 1 to 100. Configure the same inbound reply settings and trusted mail boundary used for webhooks.

Unread messages are fetched without marking them seen. The poller uses the existing inbound routing and receipt logic. When Message-ID is absent it derives a stable ID from the server, account, folder, UIDVALIDITY and UID. Successful handling (including an intentional rejection) marks the message seen. Review unread mail after failures and handle oversized mail separately. The size limit is 10 MiB. The poller never deletes messages.
