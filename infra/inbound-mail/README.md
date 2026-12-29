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

An unrecognized or inactive recipient yields a system-only `INVALID_ALIAS` receipt.
The backend keeps the deployment, SES message ID, S3 locator, status and audit metadata
for deduplication. It stores no envelope addresses, sender or attachments. It acknowledges
the SQS notification after commit and never fetches the original for invoice processing.
The bucket lifecycle policy controls expiry of the original. Inventory passes and duplicate
notifications preserve the terminal result, even if someone later claims that address.

## Invoice Inbox activation

Configure `ETGO_INBOUND_MAIL_DOMAIN` with the same dedicated subdomain as `InboundDomain` (Openbravo property `etendo.go.inbound.mail.domain`). An administrator of the organization can enable the alias and edit the exact sender allowlist in Invoice Inbox. The server scopes settings and history to the authenticated client, the active writable organization and the configured deployment.

When an administrator saves with reception enabled, the server assigns a dedicated technical user to the organization's alias if `ETGO_MAIL_ALIAS.INVOICE_USER_ID` is empty. This also applies to previously configured aliases. The alias, sender list, user and role commit together. A failed setup rolls back the entire save. Viewing settings or saving with reception disabled creates no identity.

The user is active for the worker, locked for sign-in and has no login credentials or invitation. Its manual, non-administrator role grants write access only to the recipient organization. It has read-only access to the product catalog for OCR matching and no window grants. The worker checks that readable organizations stay within its natural hierarchy plus shared reference data at organization `0`.

To verify activation, save the suggested address and check that `deliveryReady` is true. Changing the address, editing senders or disabling and re-enabling reception keeps the same user. The server never takes a user or role ID from the request. If an existing identity was deactivated, saving preserves that decision. When `deliveryReady` remains false, ask Platform to inspect the existing association. Accepted receipts stay staged until an active identity is available.

## Verify attachment delivery

Send a synthetic PDF larger than 16 KiB as a Base64 attachment and compare the stored PDF byte for byte with the original. The reader decodes the full attachment up to the same 10 MiB limit as manual uploads. It reads at most one extra byte so the consumer can reject oversized files with `attachment_too_large` before storage. A `DELIVERED` receipt records the handoff to Invoice Inbox. Check the document separately for OCR results.

## Preview legacy address changes

New organizations start with a normalized organization name. Saving an address reserves it
for that organization, including after a rename. Only the active organization is editable.
A former address stops routing immediately after the change.

For a separate migration, review the CSV from `LegacyAliasPlan.java`. It selects existing
unreserved UUIDv4 aliases on the specified domain, skips inactive clients and organizations,
and simulates the normal allocation in a single transaction that always rolls back.
Run on an isolated database copy with the updated schema. The preview takes row locks.
Verify ownership and coordinate the cutover with senders before replacing any address.
Organizations without an alias need separate provisioning. The preview never enables mail
permanently or provisions a technical user.

From the Etendo root after local-env has built GO, supply JDBC_URL, PGUSER and PGPASSWORD
through the environment, then run the following commands with the intended domain.

```sh
out=$(mktemp -d)
cpth="build/classes:build/local-env/catalina/webapps/etendo/WEB-INF/lib/*"
javac -proc:none -d "$out" -cp "$cpth" modules/com.etendoerp.go/infra/inbound-mail/LegacyAliasPlan.java
java -cp "$out:$cpth" com.etendoerp.go.inboundmail.LegacyAliasPlan inbox.example.org
```
