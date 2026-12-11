# Organization inbound mail

Deploy `template.yml` in one account and a Region that supports SES email receiving. Use a dedicated receiving subdomain, an existing receipt-rule set, and the IAM role of the Etendo workload. The stack creates a rule disabled by default. Activate the rule in the intended rule set after checking the MX record, ordering, workload configuration and queue subscription.

Configure the worker with the IAM role's default AWS credential chain and these settings:

| Environment variable | Value |
| --- | --- |
| `ETGO_INBOUND_MAIL_QUEUE_URL` | `QueueUrl` output. Leaving it empty disables the worker. |
| `ETGO_INBOUND_MAIL_BUCKET` | `OriginalBucket` output |
| `ETGO_INBOUND_MAIL_PREFIX` | `ObjectPrefix` output |
| `ETGO_INBOUND_MAIL_REGION` | `ReceiptRegion` output |
| `ETGO_INBOUND_MAIL_ENVIRONMENT` | Stable deployment identifier, unique within the database |

The equivalent Openbravo properties start with `etendo.go.inbound.mail.` and end with `queue.url`, `bucket`, `prefix`, `region` or `environment`.

Keep producers for the receipt queue restricted to its dedicated SNS subscription and authorized redrive operators. The worker trusts SES's envelope metadata from that queue. It acknowledges recognized receipts after the database commit. Unreadable notifications, object-location mismatches and persistent processing failures flow to the processing dead-letter queue. SNS delivery failures use the separate delivery dead-letter queue.

The inventory scans private originals older than ten minutes in bounded pages. A missing notification creates a diagnostic receipt without an organization. Recover it by restoring the original trusted SES notification from the applicable dead-letter queue. Replaying an S3 object alone cannot recover the SMTP envelope. Check both dead-letter queues before the originals expire.

A staged delivery is `READY` only after Platform resolves a single organization and accepts the authentication and content checks. The Invoice Inbox consumer claims and completes delivery separately.

A DMARC pass is eligible when both content scans pass. For a gray DMARC verdict, the fallback requires SES to report an SPF pass and an exact domain match between the SMTP sender and the single From mailbox. A gray result with only DKIM evidence stays in diagnostics because the notification does not reliably pair individual passing signatures with their signing domains.
