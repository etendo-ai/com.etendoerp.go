# Backend Observability

`com.etendoerp.go` exposes backend KPI telemetry through
`NeoTelemetryService` in `com.etendoerp.go.schemaforge.telemetry`.

The service is intentionally fail-open: telemetry sink failures are logged and
swallowed so observability never blocks the business operation.

## Event Contract

Backend telemetry event names use the `backend_` prefix. Event constants live in
`NeoTelemetryEvents` and mirror the App Shell event catalog where a frontend
event exists.

Current constants:

- `backend_accounting_entry_generated`
- `backend_accounting_entry_created`
- `backend_accounting_entry_validated`
- `backend_accounting_link_validated`
- `backend_acceptance_integrity_check_completed`
- `backend_ocr_field_accuracy`
- `backend_ocr_extraction_evaluated`
- `backend_bank_match_attempted`
- `backend_bank_reconciliation_match_evaluated`
- `backend_asset_created`
- `backend_depreciation_calculation_validated`
- `backend_email_invoice_ingested`
- `backend_invoice_ingestion_completed`
- `backend_master_data_quality_evaluated`
- `backend_monthly_close_started`
- `backend_monthly_close_completed`
- `backend_role_assignment_validated`
- `backend_stock_count_reconciled`
- `backend_stock_movement_validated`
- `backend_write_operation_completed`
- `backend_contact_created` (ETP-5791)
- `backend_contact_type_changed` (ETP-5791)
- `backend_goods_shipment_completed` (ETP-5908)
- `backend_bank_bounce_pair_decided` (ETP-5581)
- `backend_bank_bounce_pair_restored` (ETP-5581)
- `backend_bank_bounce_suggestions_applied` (ETP-5581)
- `backend_remittance_file_generated` (ETP-6247)
- `backend_manual_currency_created` (ETP-6365)
- `backend_foreign_currency_invoice_completed` (ETP-6365)
- `backend_portal_document_sent` (ETP-6209)
- `backend_portal_document_downloaded` (ETP-6209)
- `backend_quotation_decided` (ETP-6209)
- `backend_portal_opened` (ETP-6209)
- `backend_portal_email_sent` (ETP-6209)
- `backend_portal_document_opened` (ETP-6209 KPIs)
- `backend_portal_value_interaction` (ETP-6209 KPIs)
- `backend_portal_session_engaged` (ETP-6209 KPIs)
- `backend_portal_pdf_downloaded` (ETP-6209 KPIs)
- `backend_portal_etendo_click` (ETP-6209 KPIs)
- `backend_invoice_inbox_document_confirmed` (ETP-6051; processing times ETP-6615)

### When the backend emits to Mixpanel (ETP-5466)

`MixpanelNeoTelemetrySink` submits only when `MixpanelNeoTelemetryConfig.isConfigured()`: the
switch **and** a token. The switch, `etendo.go.mixpanel.enabled` (JVM / `Openbravo.properties`)
or `ETGO_MIXPANEL_ENABLED`, defaults to **`false`**; only `true` / `Y` turn it on. A developer
machine with a token in `Openbravo.properties` / `gradle.properties` therefore sends nothing:
before ETP-5466 it defaulted to `true` and local traffic landed in the production project.

Every environment that must emit (production, and staging/experimental if wanted) sets
`ETGO_MIXPANEL_ENABLED=true` in its deployment, plus the token and its own
`etendo.go.mixpanel.distinctId` / `ETGO_MIXPANEL_DISTINCT_ID` (a local validation uses
`neo-backend-localhost`), so backend events of each environment are told apart. The browser side
follows the same rule by host: see schema_forge `docs/ops/app-shell-observability.md`.

### Added to every event by the Mixpanel sink (ETP-5581)

`MixpanelNeoTelemetrySink` adds two properties to **every** backend event it submits, after the
caller's properties (neither key is on the allowlist, so a caller can never set or spoof them):

| Property | Value |
|---|---|
| `environment` | the deployment: `etendo.go.mixpanel.environment` / `ETGO_MIXPANEL_ENVIRONMENT` when set, else the deployment's `DD_ENV` (Datadog agent property `dd.env`; the ECS tasks already declare `production`, `experimental`, `staging`), else `unknown`. Lower-cased, with Datadog's aliases folded (`prod` → `production`, `stage` → `staging`), so a KPI collector can filter `environment = production` |
| `$insert_id` | a random 32-hex id per emission (`NeoTelemetryEvent.getInsertId()`), which Mixpanel uses to drop a duplicate submission of the same event. It identifies the emission, never a record |

The log sink does not print them.

### Common identity on every event (ETP-6228)

Platform's agreement of 2026-11-02: the sink also adds the common identity, last, so a caller
property can never set or replace it. Every id is an internal identifier (no name or email); a part
that cannot be resolved is left out, never guessed:

| Property | Value |
|---|---|
| `ad_user_id` | the `AD_User_ID` of the session (or of the row, for MCP usage) |
| `ad_client_id` | the `AD_Client_ID` the event happened under; same value as the SPA's |
| `account_id` | transition: the former name of `ad_client_id`, same value, so saved reports keep working. Drop it once they move |
| `etgo_account_id` | the `ETGO_Account` that **owns** the client (the account of its flagged owner user, `OwnerSupport.findOwnerUserId`), not the account of whoever is signed in. Absent for a client with no owner flag |
| `tenant_type` | `demo` or `productive`, from the environment lifecycle (the source of `environmentType`) |

`NeoTelemetryIdentity` is resolved once per event, from one client, when the event is built, by
`RuntimeNeoTelemetryIdentityResolver`: the user and client come from the explicit arguments or the
session (`OBContext`; the session's user only for the session's own client, never another tenant's),
and `etgo_account_id` and `tenant_type` are looked up together for that client, cached for 60 s
(at most 256 clients, least recently used out first; the owner account also sits in the
`OwnerAccountResolver` 60 s cache, so a transfer shows up within two minutes).
The lookup runs in its own DAL session through `IsolatedDalRead` (ETP-6386), never on the caller's
session and never on a sender thread: a failed query cannot poison a request's transaction, a
sender thread never opens a session nothing closes, and the read ends with a rollback, so telemetry
never writes (the tenant type can insert an `AD_Preference`; the rollback discards it). It waits at
most 5 s; on a timeout or any failure the event goes out with `ad_user_id` and `ad_client_id` but
without `etgo_account_id` and `tenant_type`. The facts are not cached, but the client is skipped for
30 s (a negative cache, also bounded to 256 clients) so a slow database does not make every event
wait 5 s; after that the next event retries. The isolated read shares its 4 workers with the
reports (a timed-out read is cancelled and removed from the queue). The cache lock is not held
during the lookup. System context (client or
user `0`) or no session means no identity: events from a scheduler or an anonymous endpoint go out
without the ids.

Emitters that send from a background thread (`BankBounceKpiTelemetry`, `ContactTypeTelemetry`,
`AccountingKpiTelemetry`, `GoodsShipmentTelemetry`, `InvoiceInboxTelemetry`, `PortalKpiTelemetry`,
`RemittanceFileTelemetry`)
capture the identity on the calling thread through the service (`NeoTelemetryService.captureIdentity`,
so it uses the service's own resolver) and hand it to the sender (`NeoTelemetryIdentity.runWith`);
`McpSessionManager.executeInContext` captures it for the call's client and user on the request
thread, while the call's context and DAL session (owned by `DalRequestFilter`) are live, and the row
carries it to the writer thread, which has no session and never touches `OBDal`. A new emitter
must capture the identity on the request thread, at its public entry point (never inside an
after-commit callback or on the sender) and hand it over with `runWith`; the resolver itself never
touches the caller's or a sender's session. Portal customer-triggered events run in System context
and so carry no `ad_user_id`; app-side ones carry the signed-in user's.

The same owner account is exposed to the SPA as `environment.etgoAccountId` in `GET /sws/go/session`
(`OwnerAccountResolver`), so both sides send one `etgo_account_id`.

**Open items.** The backend `distinct_id` stays the fixed per-deployment value; the proposal (SHA-256
of `ad_user_id` with a per-deployment secret salt) is pending sign-off and is not shipped. Platform
must still name the `ETGO_Account` lookup table's test-account flag in Mixpanel.

`backend_write_operation_completed` is emitted by NEO CRUD for write methods
only: `POST`, `PUT`, `PATCH`, and `DELETE`. `GET` requests are not emitted to
avoid high-volume read telemetry. Since ETP-6557 it carries `channel` (`rest`, `mcp`, `rest_batch`,
`mcp_batch`, from `NeoWriteChannel`). The authoritative per-write record, every channel included,
is the `neo.write.completed` usage event (`neo-headless.md` 4.15).

## Feature context and request correlation (ETP-5646)

`NeoRequestContextFilter` (`@WebFilter /*`) correlates a first-party NEO request with the SPA's RUM
view. The SPA sends `X-Etendo-Feature` (a key such as `window.sales-order`, validated by
`NeoFeatureContext`: four kinds, lower-case, at most 80 characters) and optionally `X-Request-Id`
and the W3C `traceparent`.

- The header is **attribution only**. It is honoured when the request has no `Origin` (same
  origin / direct navigation) or an `Origin` allowlisted by `CorsUtils`; otherwise it is ignored. A
  malformed value is dropped, never repaired.
- User and tenant come from the authenticated session only: `EnvironmentRequestAuthenticator.bind`
  calls `NeoRequestLogContext.bindIdentity(AD_User_ID, AD_Client_ID)`. A request header can never
  set them.
- Per-request log4j2 context keys (`request_id`, `feature_key`, `operation`, `ad_user_id`,
  `ad_client_id`, `frontend_trace_id`) are removed in the filter's `finally`, also on an error status
  or an exception. Work handed to another thread uses `NeoRequestLogContext.wrap(Runnable)`.
- ETP-6278: two more keys, `neo_spec` and `neo_entity`, name the NEO route being served (the MCP
  tool's spec and entity for `/sws/mcp`). They are opened by `NeoRequestLogContext.route(...)` in
  `NeoServlet` and `McpToolRouter`, restored on close, set with or without a feature header, and
  hold internal opaque identifiers only (a value that is not one is not put). `/sws/neo/batch` has
  only `neo_spec=batch`. A write-failure line also carries its own context in the message
  (`neo-headless.md` 4.3.8).
- One JSON line per request with a feature, logger `com.etendoerp.go.telemetry.NeoRequest`:
  `event=neo_request`, `outcome` (`success` < 400, `rejected` 4xx, `error` 5xx, `rollback` when an
  exception left the chain), `operation` (`read`/`write`), `http_status`, `latency_ms`, `dd.trace_id` /
  `dd.span_id` (only when the Datadog Java agent is attached; copied as strings) and
  `service`/`env`/`version` from `DD_SERVICE`/`DD_ENV`/`DD_VERSION`. No path, query, payload, name or
  e-mail.
- `CorsUtils.apply` adds `X-Etendo-Feature` and `X-Request-Id` to `Access-Control-Allow-Headers`.

This line observes the HTTP response. It is **not** the committed-business-outcome metric: that is
the existing `backend_*` telemetry event of each operation, emitted after commit. See schema_forge
`docs/ops/feature-usage-and-correlation.md` for dashboards, sampling, forwarding and APM
prerequisites.

## Slow request log (`RequestTimingFilter`)

`RequestTimingFilter` (`@WebFilter /*`) logs `Slow Etendo GO request: <method> <url> took N ms (threshold T ms)`
at `error` level when a request takes longer than its threshold:

- **10 s** for every route (the budget of a normal CRUD call).
- **60 s** for the two ValerIA support-chat POSTs that wait on an LLM turn through the external ADK:
  `POST .../sws/support/conversations` and `POST .../sws/support/conversations/{id}/messages`.
  `rating`, `close`, `reopen`, `escalate`, `jira-webhook`, `internal/*` and every GET keep 10 s.
  A 10-60 s chat turn is therefore not reported; to follow that latency use the ADK line below or a
  Datadog monitor, not this error.
- **60 s** also for `POST .../sws/copilot/executeTool` (ETP-6554), the Copilot tool call behind the
  purchase-invoice OCR. The copilot module bounds it with `copilot.executeTool.timeout.seconds`
  (default 55 s, then `504 "Copilot tool timed out"` plus a `warn`), so a normal OCR is not reported
  and a call that reaches this error has outlived its own timeout. `/sws/copilot/file` and the
  other Copilot routes keep 10 s.
- **120 s** for `POST <context>/sws/go/onboarding` (with or without a trailing `/`, ETP-6482). It
  provisions a tenant synchronously and streams NDJSON with a heartbeat; observed runs take 14-30 s,
  so the general threshold flagged every successful one. Sub-paths (`/onboarding/draft`,
  `/onboarding/first-steps`) and other methods keep 10 s. The per-step timing of onboarding is in
  `docs/onboarding-flow.md` → *Performance observability*.

A new long-running endpoint gets its own explicit entry in the filter, with its reason here; do not
raise the general threshold, which would hide slow CRUD/NEO calls. The line is observational: the
request always continues unchanged, and the line carries the threshold it was compared against.

The line can carry an optional `[detail]` between the URL and `took` (today only MCP sets one; NEO REST
uses a second line, see below):

```
Slow Etendo GO request: POST /sws/go/onboarding took 132034 ms (threshold 120000 ms)
Slow Etendo GO request: POST /sws/mcp [mcp method=tools/call tool=etendo_list spec=sales-order] took 20112 ms (threshold 10000 ms)
```

- A servlet adds the detail by setting the request attribute
  `RequestTimingFilter.SLOW_REQUEST_DETAIL_ATTRIBUTE` to a short `String`. The filter reads it only when
  the request exceeded its threshold (it never reads the body), replaces control characters, and cuts it
  to 200 characters (a cut detail ends in `...`). Without the attribute, or with a blank one, the line is
  exactly the format above without brackets.
- `SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE` (ETP-6750) takes the same kind of summary, with the same
  control-character and length rules, but leaves the slow line untouched and logs a second line at `warn`:
  `Etendo GO slow-request detail: [<detail>] elapsed=<N>ms threshold=<T>ms`. Prefer it for a new detail: a bracket before `took` changes
  what Datadog parses from the slow line (see *Datadog impact* below).
- The detail must never hold arguments, filters, record ids, user or tenant data.
- `McpServlet.doPost` (ETP-6560) sets it right after parsing the JSON-RPC message, before routing:
  `mcp method=<method>`, plus `tool=<tool> spec=<spec>` for `tools/call` (spec from
  `ToolRegistry.resolveSpecName`, omitted when the tool has none). Each value is limited to
  `[A-Za-z0-9/_.:-]` and 64 characters. `resources/read` URIs are not included. A request that fails before
  the message is parsed (authentication, access check, malformed JSON) carries no detail and logs the plain line.
  MCP requests keep the general threshold.
- `etendo_batch` (ETP-6698) carries its specs per operation or step, so its detail adds
  `ops=<n> async=<true|false> specs=<a+b>` for the `operations` form (`async` defaults to `true`) or
  `steps=<n> specs=<a+b>` for the `steps` form (specs starting with `$` are skipped). Specs are
  distinct, in first-appearance order, sanitized like the other values and cut after 5 with `+...`.
  Never a body, an operation id or a record id. Malformed arguments leave the detail at `tool=etendo_batch`.

```
Slow Etendo GO request: POST /sws/mcp [mcp method=tools/call tool=etendo_batch ops=3 async=false specs=sales-order+business-partner] took 14210 ms (threshold 10000 ms)
```

- **NEO REST (ETP-6750):** `NeoServlet` sets `neo method=<M> spec=<spec> entity=<entity>` on the separate
  detail line (`SLOW_REQUEST_DETAIL_LINE_ATTRIBUTE`) right after the path is parsed (entity omitted when the
  route has none). The production layout (`config/log4j2-web.xml`, `%d [%t] %-5p %c - %m%n`) does not print
  `rid`, so do not join the two lines by it (the same limit applies to the other `rid` correlations in this
  section). The detail line is logged on the same thread right after the slow line: join them by thread name and
  timestamp, and match its `elapsed=` with the slow line's `took`. A CRUD `DELETE` on the default path appends
  ` remove=<ms>ms`: the time of core's `DefaultJsonDataService.remove`, i.e. its commits, the cascade of
  child collections, the `EntityDeleteEvent` observers and the foreign-key checks, also when it fails. Values are
  limited to `[A-Za-z0-9/_.:-]` and 64 characters. Never a record id, an action, the query string or the body.
  Requests that fail before the path is parsed get no detail line; MCP keeps its bracketed detail.
  Which phase inside `remove` dominates a slow `AD_User` delete is still open:
  follow-up: Find the slow phase of the AD_User delete with production evidence

```
Slow Etendo GO request: DELETE /sws/neo/contacts/contact/<id> took 14870 ms (threshold 10000 ms)
Etendo GO slow-request detail: [neo method=DELETE spec=contacts entity=contact remove=14210ms] elapsed=14870ms threshold=10000ms
```

- **Datadog impact:** none on the NEO slow line, whose text does not change, so the etendo-core log pipeline
  keeps extracting `@etendo.request.duration_ms` and `@etendo.msg_key`, the field monitor 125091582
  ("etendo-core: error NUEVO") groups by, stays as before. The detail line is `warn`, so that monitor
  (`status:error`) does not count it. The pipeline is not in this repository.
- **Batch breakdown:** `BatchService.executeBatch` (MCP synchronous batch, REST `/sws/neo/batch` and each
  row of an async job) logs one `warn` when a call takes longer than 10 s, on success and on failure:
  `[BATCH] slow batch: committed=<bool> <reached> of <n> op(s) reached in <T> ms (preprocess <a> ms, write <b> ms, commit <c> ms); slowest op index <i> spec=<s> entity=<e> took <d> ms; specs=<a+b>`.
  `preprocess` is the MCP body transforms (0 on REST), `write` the create/delete of each record,
  `commit` the commit plus the after-commit actions. It never names an operation id, a body or a
  record id. Correlate it with the slow-request line through the request's `rid` (an async job row runs
  on a worker thread and has no `rid`). `log.debug` adds one line per operation. The invoice-inbox unit
  (`executeInCallerTransaction`) is not covered: the caller owns its commit.
- **Datadog impact of the MCP bracketed detail** (`etendo_batch` included): the slow lines sampled in
  production with a `[mcp ...]` detail have no `@etendo.request.duration_ms`, so do not rely on that
  attribute for `/sws/mcp`, and their `@etendo.msg_key` stops before the bracket, with a trailing space
  (`... POST /etendo/sws/mcp `), so monitor 125091582 groups all of them together, whatever the tool.
  Fixing both needs a change in the etendo-core log pipeline, which is not in this repository.
  Correlate a slow line with the call's other log lines through the request's `rid`.

`SupportIntegrationClient.sendToAdk` logs each ADK call as `ADK /run for session <id> took N ms (status S)`
(`info`), and a timeout as `ADK /run timed out after N ms for session <id>` (`warn`); only the duration
and the session id are logged. A timeout still returns no reply, so the conversation stores the stub reply.

The `/run` timeout is 120 s by default. Set `support.adk.runTimeoutSeconds` (Etendo.properties) or
`ETGO_SUPPORT_ADK_RUN_TIMEOUT_SECONDS` to change it; a non-numeric or non-positive value falls back to 120 s
with a warning. It is read once at startup, so changing it needs a Tomcat restart.

## Payload Safety

Payloads are allowlisted before reaching the sink.

Allowed low-cardinality keys:

- `account_id` — the tenant (`AD_Client_ID`); the web client sends the same key. No business
  record id of any kind (contacts, documents, ...) — legal rule ETP-5791; the internal identity ids
  of the ETP-6228 section above are allowed. The PM confirmed on 2026-11-19 that `ad_user_id` is
  allowed: the rule forbids business record ids only.
- `category`
- `change_origin`
- `change_trigger`
- `channel`
- `conversationKey` (ETP-6557: the copilot conversation of a `backend_mcp_tool_call_completed`,
  an opaque id validated as `[A-Za-z0-9_-]{1,60}`)
- `confidence` (ETP-5581)
- `currency` — an ISO code, three upper-case letters or digits; any other value is dropped (ETP-6365)
- `currency_origin` — only `manual` or `auto` (ETP-6365)
- `decision` (ETP-5581)
- `detection_signal` (ETP-5581)
- `direction` — only `AR` or `AP`, any other value is dropped (ETP-6247)
- `invoice_type` — only `sales` or `purchase` (ETP-6365)
- `internal` (ETP-6230) — boolean: the tenant owner's e-mail domain is internal (see *Accounting Calendar KPIs*)
- `entity`
- `entityType`
- `flow`
- `kpiId`
- `module`
- `operation`
- `source`
- `specName`
- `status`
- `surface` (ETP-5581)
- `type`
- `types_source`

Allowed boolean keys (a non-boolean value is dropped):

- `adjacent` (ETP-5581)
- `adjusted` (ETP-6051)
- `ambiguous` (ETP-5581)
- `chosen_among_alternatives` (ETP-5581)
- `critical`
- `flag_enabled`
- `is_customer`
- `is_regeneration` (ETP-6247; no longer sent since the SEPA file is not stored, still allowed)
- `is_vendor`
- `previous_is_customer`
- `preselected` (ETP-5581)
- `preselection_changed` (ETP-5581)
- `previous_is_vendor`
- `supportRequested`

Allowed numeric keys:

- `accuracy`
- `attempt`
- `count`
- `correctCount`
- `days_since_created` (0–36500)
- `days_since_decided` (0–36500, ETP-5581)
- `durationMs`
- `extraction_seconds`, `processing_seconds`, `review_seconds` (0–86400, Doubles of one decimal, ETP-6615)
- `httpStatus`
- `invoice_count` (0–1000000, ETP-6247)
- `pairs_shown`, `pairs_discarded`, `pairs_unchecked`, `pairs_sent_to_panel` (0–1000000, ETP-5581)
- `position`
- `score`
- `signals_count` (0–3, ETP-5581)
- `step`
- `total`
- `value`

Numeric keys must receive finite numeric values within their configured bounds.
String and boolean values are dropped for numeric keys.

Allowed list keys (ETP-6247) — a collection whose every element is one of the listed values; it is
sent sorted and deduplicated, as a JSON array. An empty collection, a non-collection or any unknown
element drops the whole property:

- `role_groups` — `warehouse`, `sales`, `purchasing`, `finance`, `admin`, `other`: the SPA's
  ETP-6043 property, computed in Java by `NeoRoleGroups` (the system role templates composed into
  the user's personal role, `admin` for the client-admin role, `other` otherwise).

The denylist always wins. Do not pass secrets, raw URLs, document numbers,
record ids, names, labels, OAuth values, authorization values, or user-entered
free text.

## NEO Write Timing

`NeoCrudHandler` wraps write operations with `NeoTelemetryService` and emits:

```text
backend_write_operation_completed
```

Properties:

- `source`: `neo`
- `specName`: NEO spec name
- `entity`: NEO entity name
- `operation`: `create`, `update`, or `delete`
- `status`: `success` or `failed`
- `durationMs`: rounded operation duration
- `httpStatus`: response status when available

The event intentionally excludes `recordId`, request body, response body,
document numbers, labels, and backend error messages.

## Bank Reconciliation KPIs

`ReconciliationHandler` emits authoritative aggregate telemetry for the bank
reconciliation matching flow:

- `backend_bank_match_attempted`: emitted by `GET action=autoMatch` after the
  preview engine evaluates pending bank-statement lines.
- `backend_bank_reconciliation_match_evaluated`: emitted by
  `POST action=applySuggestions` after accepted suggestion groups are applied.

Properties:

- `source`: `neo`
- `kpiId`: `bank_reconciliation_match_rate`
- `module`: `bank-reconciliation`
- `entityType`: `bankStatementLine`
- `flow`: `auto-match` or `apply-suggestions`
- `total`: pending lines evaluated, or suggestion groups requested
- `count`: groups found, or groups attempted
- `correctCount`: operations proposed by preview, or groups successfully applied

The events intentionally exclude financial-account ids, statement-line ids,
transaction ids, document numbers, descriptions, partner names, and raw
statement text.

## Contact Type KPIs (ETP-5791)

`ContactTypeTelemetry` (`schemaforge/handlers`) emits two events for contacts (`C_BPartner`) written
through NEO — the `contacts/businessPartner` header (`BusinessPartnerHandler`) and the
`contacts/customer` / `contacts/vendorCreditor` tabs (`ContactTypeFlagGuardHandler`). They are
emitted whether the `contact-category-type` flag is on or off; `flag_enabled` is the segment.

**Only after commit.** The post-hook hands the event to `NeoBatchScope.runAfterCommit`: a single
REST or MCP write is already committed by core when `afterHandle()` runs, so it is sent at once;
inside `/sws/neo/batch` or `etendo_batch` (sync or async job, i.e. imports) it is queued and sent
only after the batch / row commits, so a failed import row sends nothing. A rejected write never
reaches the post-hook. Sending runs on one bounded background thread (`contact-kpi-telemetry`,
queue 1000, drop when full) so a save never waits on Mixpanel.

**No retries.** `NeoTelemetryService` sends each event once and swallows sink failures. Since
ETP-5581 the Mixpanel sink adds a random `$insert_id` to every event (see *Added to every event by
the Mixpanel sink*), so a duplicate submission is dropped by Mixpanel; there is still no retry.

`backend_contact_created` — a contact create was committed.

| Property | Value |
|---|---|
| `account_id` | tenant `AD_Client_ID` |
| `is_customer`, `is_vendor` | the stored types after the create |
| `types_source` | per flag `explicit` (caller sent it), `inherited` (taken from the category — flag on only), `default` (neither: AD/mandatory defaults `IsCustomer=Y`, `IsVendor=N`; always the case for an omitted flag while the flag is off, and with it on when the category defines no type); `mixed` when the two flags differ |
| `channel` | see below |
| `flag_enabled` | `contact-category-type` as evaluated for this write |
| `internal` | boolean, the tenant owner is on an internal e-mail domain (`NeoInternalTenant`, the rule of *Accounting Calendar KPIs*), read on the sender thread with its own pool connection, never in the request's transaction |
| `ad_user_id`, `ad_client_id`, `etgo_account_id`, `tenant_type` | the common identity, captured on the request thread before the send is deferred |

`backend_contact_type_changed` — an existing contact's `IsCustomer`/`IsVendor` actually changed
(compared stored-before vs stored-after) and the write was committed. Not sent for a write that
leaves both unchanged, for a rejected write, nor for SQL data-fixes (they bypass NEO).

| Property | Value |
|---|---|
| `account_id` | tenant `AD_Client_ID` |
| `previous_is_customer`, `previous_is_vendor` | stored types before the write |
| `is_customer`, `is_vendor` | stored types after the write |
| `days_since_created` | whole days between the contact's `Created` and now, computed in the backend |
| `change_trigger` | `category_change` when the same write moved the contact to another category, else `checkbox` |
| `change_origin` | `system` when the backend re-inherited the types from the new category (flag on, write carried neither flag), else `user` (the caller sent them — the Contacts form sends its overwritten checkboxes on a category change, so that case reads `category_change` + `user`) |
| `channel`, `flag_enabled`, `internal`, common identity | as above |

`channel` is what the server can actually tell apart (`NeoWriteChannel`): `rest` (single
`/sws/neo` write — the SPA form and any other REST client are indistinguishable), `mcp` (MCP tool
call), `rest_batch` (`/sws/neo/batch`, sync or async — SPA imports and document/OCR ingestion
included, not distinguishable from each other), `mcp_batch` (`etendo_batch`, sync or job). Telling
UI from document vs OCR apart would need a client-sent marker; none exists today.

Contacts created outside NEO CRUD (demo-data transfer, onboarding sample data) emit nothing.

**KPI scope (ETP-6365 criterion).** The contact-category KPIs count only productive tenants and
leave internal ones out: filter `tenant_type = productive` and `internal != true`. `internal` is
sent since this change (ETP-5791); earlier events do not carry it.

## Accounting Calendar KPIs (ETP-6230)

`AccountingKpiTelemetry` (`schemaforge/telemetry`) emits four events for the accounting-calendar
KPIs (ETP-5577). All carry `account_id` (tenant `AD_Client_ID`) and `internal`; nothing else
identifies anybody.

| Event | Emitted | Once? | Properties |
|---|---|---|---|
| `backend_productive_environment_created` | right after the onboarding commit (`EtendoGoJwtServlet`), only when `preparation.paidUpgrade` | by construction (a paid upgrade is a new tenant) | - |
| `backend_calendar_review_completed` | Primeros pasos confirm / regenerate (after its commit) and a successful manual **open** in `PeriodOpenCloseHandler` | once per tenant **per kind** (so up to two per tenant, one per origin: KPI 1a needs the `first_steps` one even when a manual open came first; reports count distinct `account_id`) | `type` (`confirm`, `modify` for regenerate), `source` (`first_steps`, `calendar_window` REST, `mcp`, `batch`) |
| `backend_first_document_processed` | outcome probe after a successful write | once per tenant | about the **document found**, not the write that triggered the probe: `entity` (its table, e.g. `c_invoice`), `operation` (`post` when the row is `Posted='Y'`, else `complete`), `documentAt` (its `updated`, ISO-8601); `source` = channel of the write that revealed it. The event is **dated at `documentAt`** (now, if older than Mixpanel's 5-day `/track` limit) |
| `backend_period_refused` | every refusal keyed `PeriodNotAvailable` / `PeriodNotValid` | no | `operation`, `source`, `errorCode`, `entity`, `specName` |

`source` for the last two: `spa` (any REST call that is not a batch), `mcp`, `batch` (REST batch,
MCP `etendo_batch`, MCP `etendo_action_batch`, async batch rows). One rule for every batch. The
manual-open review derives its `source` from the write channel instead; see Limitations.

**Population.** Review, first-document and signup events only for tenants carrying
`ETGO_CalendarReviewRequired` (productive tenants onboarded after ETP-5577; permanent marker; the
signup event is emitted for every paid onboarding). `backend_period_refused` goes out for every
tenant. Follow-up: `tenant_type` when ETP-6072 lands; `ad_client_id` when ETP-6228 lands.

**Threading.** The hooks only *enqueue* small values (probe: `{clientId, source}`; refusals also entity and operation) (REST:
`NeoServlet` / `NeoPseudoSpecDispatcher`; MCP: `McpAccountingKpiObserver`, called from
`McpServlet.recordToolCall` *before* the `McpUsageLogger.isEnabled()` early return, so the KPI does
not depend on the usage-log switch; async batch: the `BatchJobService` worker). One daemon sender
(`accounting-kpi-telemetry`, queue 1000, drop when full) then does gate, probe, emit and marker on
its **own** connection from `ExternalConnectionPool` (like `McpUsageLogger`): zero SQL on the
business connection, nothing a failure can propagate to the request. Errors are logged at debug
and forgotten.

**Probe cost control.** The probe scans seven tables, six of which have no `ad_client_id`-leading index, so it is
bounded: at most **one probe per tenant per 60 s**. A write while a probe is already scheduled adds
nothing (that probe runs after it); a write inside the 60 s window after a probe marks the tenant
pending and the probe runs when the window ends, so no write is ever dropped (ETP-6230 QA: the
completing write used to be skipped and the event arrived on a later, unrelated write, hours late).
The pending flag is cleared when the probe starts, so a write during a probe schedules the next one.
A tenant found *not* review-required is skipped for 10
minutes (a TTL, not permanent, because the marker can be set later). The probe also runs about
**5 s after** the write is queued, not at once: the request's transaction is committed by
`DalRequestFilter` after the hook returns, and the probe runs on its own connection, so it can only
see committed rows. If the commit takes longer than the delay, that document is found by the
tenant's next probe (see Limitations). Refusal and review emits are immediate.
*Open check:* run `EXPLAIN (ANALYZE)` of the probe query on the production read replica for the
largest tenants before relying on the 60 s interval.

**Markers** are client preferences, written by the sender after the event is emitted:
`ETGO_KpiReviewFirstStepsSent`, `ETGO_KpiReviewManualOpenSent`, `ETGO_KpiFirstDocSent` (no AD
change). A lost marker can only cost a duplicate event; reports count distinct `account_id`.
Tenants whose first document was reported are also kept in a positive-only in-memory set.

**First-document probe.** Is any document of the tenant `Processed='Y' OR Posted='Y'` in
`C_Invoice`, `M_InOut`, `FIN_Payment`, `GL_Journal`, `M_Movement`, `M_Inventory`,
`FIN_BankStatement` (all have both columns)? The list is the KPI's definition of "document" and
lives in the telemetry class; no hook branches on the entity a request touched. Orders are
excluded: `C_Order_Post` has no period check.

**`internal`.** `true` when the owner's e-mail domain is in the comma-separated list from system
property `etendo.go.kpi.internal.email.domains` / env `ETGO_KPI_INTERNAL_EMAIL_DOMAINS` (default
`etendo.software,etendo.ai,smfconsulting.es`). The owner is the earliest-created active `AD_User`
of the tenant with an e-mail. The sender reads it, reduces it to a boolean and caches it per tenant (`true` for good, `false` for 1 hour, since a tenant with no e-mail user may get one);
the address is never sent. Reports filter `internal != true`. Interim until the platform's
test-account mark exists.
Implemented once in `NeoInternalTenant` (telemetry package) since ETP-6365, which the Currency
Conversion KPIs share; the behaviour of these events is unchanged.

**Internal accounts for marketing's analytics (ETP-6648).** `InternalAccounts.isInternal(email)`
(accounts package) answers whether an account is the team's or a test account, so the SPA marks its
Google Analytics traffic as internal (`traffic_type: 'internal'`, see schema_forge
`docs/ops/app-shell-observability.md`). Internal when the address is on a domain of the list above
(`NeoInternalTenant.isInternalDomain`), has a `+qa…`/`+test…` alias, is on `mailinator.com`, or is in
the comma-separated list `etendo.go.internal.test.accounts` / env `ETGO_INTERNAL_TEST_ACCOUNTS`
(default empty; kept in the server's configuration so the browser never sees it). Only the boolean
leaves the server: `isInternal` in `GET /sws/go/me` and in the `account` of the register, login and
SSO responses.

**Refusal detection.** REST: `NeoServlet.writeResponse`, status >= 400, `messageKeys` flat, under
`error`, or under `error.detail.error` (batch envelope). MCP: the tool answer's JSON text (or, on a
prose error, `recognizeMessageKeys`), one event per failed item for `etendo_action_batch`;
`etendo_job_status` / `etendo_job_cancel` are skipped (they re-render old rows on every poll).
Async batch rows are observed in the worker as each row finishes.

**Limitations.**
- *Late detection:* a document completed or posted outside a request (async batch worker, Etendo
  Classic, background posting) is only seen on the tenant's next NEO write, whose channel becomes
  the event's `source`. The event's time is still the document's `updated`, so funnels are not
  moved by the lag (except past Mixpanel's 5-day limit, where it is sent dated now).
- `documentAt` is the row's last update: right after the first completion it is the completion or
  posting moment; when several documents already exist (a tenant that was productive before the
  event shipped) it is the earliest `updated` across the seven tables (each probe query orders by
  `updated`), which is later than the real first completion when that document was edited after
  completing (seen in production: invoices completed at signup, `updated` 46 days later). Such tenants have no cohort event and fall outside every KPI.
- `operation` of `backend_first_document_processed` comes from the row's `Posted` flag. For
  `backend_period_refused` it is the action name, else the HTTP method or MCP verb.
- *Probe lag:* the probe runs ~5 s after a write, or at the end of the tenant's 60 s window; a
  commit slower than the delay is seen on the next probe.
- `manual_open` reviews are queued with `NeoBatchScope.runAfterCommit`: inside a batch scope (REST
  `/sws/neo/batch`, MCP `etendo_batch`, sync or async) they are sent after the batch commits and
  dropped on rollback, so a rolled-back open leaves neither an event nor the permanent marker.
  Outside a batch scope `runAfterCommit` runs at once, i.e. before `DalRequestFilter` commits the
  request, so a commit that then fails costs one stray event. The review markers are shared across
  channels (REST and MCP).
- *`source` of a manual open* is taken from the write channel, not from the tool: a channel ending
  in `_batch` (`rest_batch`, `mcp_batch`) gives `batch`, a channel starting with `mcp` gives `mcp`,
  anything else gives `calendar_window`. `etendo_action_batch` opens **no** `NeoBatchScope`, so a
  manual open made through it runs on the plain `mcp` channel and reports `mcp`, not `batch`. This
  differs from `backend_first_document_processed` / `backend_period_refused`, which the MCP observer
  labels `batch` for `etendo_action_batch` and `etendo_batch` alike (by tool name).
- Not counted: opens by document category (process 168), anything done in Etendo Classic, a
  refusal that only exists as prose in an HTTP >= 500 answer (not recognised, as in the REST
  refusal identification).
- Tenants that were productive before this deploy and already have documents emit one stray
  first-document event on their next write but have no signup event, so they fall outside every KPI.
- A completion marked by `documentStatus` written raw on create (ETP-6240) is not `Processed`, so
  it is not detected, which is the right answer.

## Goods Shipment Completion KPI (ETP-5908)

`GoodsShipmentTelemetry` (`schemaforge/handlers`), called by `GoodsShipmentHeaderHandler`, emits
`backend_goods_shipment_completed` when a **sales** goods shipment is completed through the NEO
`documentAction` (REST single, REST batch or MCP). It feeds the *active client* definition of the
Movements-tab KPIs: a client with at least 5 completed sales shipments in the Monday-Sunday week.

| Property | Value |
|---|---|
| `account_id` | tenant `AD_Client_ID` |
| `flag_enabled` | `product-movements-tab` as evaluated for the request's account (`ProductMovementsPolicy.isEnabled()`); `false` when the evaluation fails |

**Fires** once for a request that moves the shipment from any status other than `CO` to `CO`, for
a shipment with `IsSOTrx='Y'` whose document type is not a return (`C_DocType.IsReturn='N'`, the
same rule as the `goods-shipment` bucket of `ProductTransactionsHandler`). A cloned shipment
(`CloneShipmentHook`) is created as a draft and fires when it is completed through the same action.

**Does not fire** for a draft, a void, a failed or rejected completion (HTTP error, or the stored
status is not `CO`), a re-run of the action on an already completed document, a customer return
(`IsReturn='Y'`), a purchase receipt (`IsSOTrx='N'`), nor for a completion done outside the NEO
action (SQL data-fixes, Classic window). Reactivating a completed shipment and completing it again
is a new completion and fires again.

**Only after commit, no retries.** Same mechanism as the Contact Type KPIs: the post-hook hands the
event to `NeoBatchScope.runAfterCommit` (queued until the batch commits inside `/sws/neo/batch` and
`etendo_batch`), sending runs on one bounded background thread (`goods-shipment-kpi-telemetry`,
queue 1000, drop when full), each event is sent once, and the Mixpanel sink adds `$insert_id` and
`environment`. The status reads run under a JDBC savepoint, rolled back on failure, so a failing read cannot
abort the PostgreSQL transaction of the completion; a failure in the background send is caught and
only logged. Cost on the request thread: two single-row reads per completion plus the
`product-movements-tab` evaluation (account lookup and flag resolution), which is memoized per
tenant for the duration of a batch (`NeoBatchScope.memoize`; the flag cannot change inside one
batch) and evaluated once per completion outside a batch. No record identifier,
document number or user data is sent.

**Not implemented:** the common properties agreed on 2026-11-02 (`tenant_type`, `ad_user_id`,
`ad_client_id`, `etgo_account_id`) are not sent by this event; they are blocked on ETP-6228.

## Customer Portal KPIs (ETP-6209)

`PortalKpiTelemetry` (`com.etendoerp.go.portal`) emits the events behind the PO's customer
portal metrics (GitHub etendosoftware/etendo-ai#22, *Métricas de éxito*) and marketing's portal
KPIs. Every event carries only allowlisted keys; the portal visit and email events added
`third_party`, `entry_doc_type`, `origin`, `piece` and `doc_type` to the allowlist
(`NeoTelemetryService`).

| Event | Properties | Fires |
|---|---|---|
| `backend_portal_document_sent` | `account_id`, `type` | once per document: the first time a portal link of an email **send** (`LINK_ORIGIN = SEND`) is confirmed delivered and no other sent `SEND` link of the same record exists. Renewals, decision links and re-sends of the same document never fire |
| `backend_portal_document_downloaded` | `account_id`, `type`, `purpose` (`preview`, `download`) | once per document: the first successful portal `/pdf` stream (the detail's automatic preview included — "downloaded" means "PDF served"; `purpose` tells them apart since the KPI design) of a document that was sent with a portal link. "First" is the atomic stamp `ETGO_PORTAL_LINK.FIRST_DOWNLOADED` on the document's first sent `SEND` link — only the request whose `UPDATE … WHERE first_downloaded IS NULL` set it emits, so concurrent downloads emit once. A document never sent with a link emits nothing: it is outside the KPI's denominator |
| `backend_portal_opened` | `account_id`, `third_party`, `entry_doc_type`, `origin` (`send`, `renewal`, `decision`, `shared`), `portal_session`, `in_universe` | once per **portal session** (`PortalSessionTracker`, table `ETGO_PORTAL_SESSION`): the first token-validated request of a tab mints a session (30 minutes idle, sliding; 12 hours at most). A reload or the SPA's re-checks inside a session do not count; two tabs opened from the email are two sessions; a deploy no longer restarts visits. `third_party` = `HMAC(per-purpose key "kpi-third-party:v1", C_BPartner_ID)` base64url — stable per customer, irreversible, omitted when the email signing secret is not configured. `portal_session` = `HMAC("kpi-portal-session:v1", session id)`. `in_universe` = entered from a `send` or `renewal` link with an origin document. `entry_doc_type` is the link's document type, `credit_note` told apart from `invoice`. The value-session KPI's denominator (`in_universe = true`) |
| `backend_portal_document_opened` | `account_id`, `portal_session`, `in_universe`, `origin` (`link`, `home`, `search`, `list`, `related`), `doc_type`, `is_origin_doc` | a document detail answered 200 for a user open (the page's `?origin=`; `refresh`, `action` and unknown origins are never recorded), once per session and document (in memory, per node) |
| `backend_portal_value_interaction` | `account_id`, `portal_session`, `in_universe`, `interaction` (`home_document`, `related_document`, `quotation_decision`), `doc_type` | the first of its type in the session (rule v1), atomic stamp on `ETGO_PORTAL_SESSION` (`HOME_DOC_AT`, `RELATED_DOC_AT`, `DECISION_AT`): (a) a document other than the origin opened from Home or the search, (b) a related document other than the origin, (c) a quotation decision request sent in the session (its confirmation, later and from the email, is not). A list open, and the origin document, never count |
| `backend_portal_session_engaged` | `account_id`, `portal_session`, `in_universe`, `first_interaction`, `entry_doc_type`, `rule` (`v1`) | the session's first value interaction (stamp `ENGAGED_AT`): the value-session KPI's numerator (`in_universe = true`) |
| `backend_portal_pdf_downloaded` | `account_id`, `portal_session`, `in_universe`, `doc_type`, `is_origin_doc`, `origin` (`detail`, `list`, `unknown`) | a `/pdf?purpose=download` served (the Download button or the card menu — never the detail's automatic preview), once per session and document; stamps `DOWNLOADED_AT`. Never a value interaction |
| `backend_portal_etendo_click` | `account_id`, `portal_session`, `in_universe`, `reference` (`learnMore`, `startFree`), `location` (`header`, `mobile`, `rail`) | `POST /sws/portal/events/etendo-click` (portal token, rate limited), once per (session, `reference`) — stamps `LEARN_MORE_CLICK_AT` / `START_FREE_CLICK_AT`, plus `ETENDO_CLICK_AT` for the session's first. A later click on the same `reference` from another `location` is not visible: only the first click's `location` is recorded. The endpoint only resumes a live session (never mints one); with none, the click is dropped. No URL, no recipient data, no cookie |
| `backend_portal_email_sent` | `account_id`, `piece` (`document_send`, `link_renewal`, `decision_accept`, `decision_reject`), `doc_type` (`document_send` only) | every portal email that actually left, on delivery after its commit: `PortalLinkService#confirm` for a document send carrying a portal link (`SEND`) and a renewal (`RENEWAL`); `PortalDecisionService#markSent` for a decision confirmation. Throttled, duplicate or failed sends never fire. Every send counts (unlike `backend_portal_document_sent`, first per document, unchanged) |
| `backend_quotation_decided` | `account_id`, `decision` (`accepted`, `rejected`), `source` (`portal`, `app`) | `portal`: a portal decision applied by its confirmation (`appliedNow`), **once per quotation and only for a quotation emailed with a portal link** — the quotation has a confirmed `SEND` link and this is its first `CONFIRMED` portal decision (checked read-only after the commit; a shared-link or other-document entry, or a second decision after a re-open, never fires), so the numerator stays inside the `backend_portal_document_sent` denominator. `app`: a rejection (`RejectQuotationHandler#reject`, so also MCP and `DocAction = RJ`), or a conversion into an order (`Convertquotation`) or an invoice (`createDraftInvoice` on a quotation) — **not** when the quotation was `ETGO_AC`, i.e. already accepted from the portal and counted then |

**Every event above also carries `internal`** (boolean, since 2026-11-30): `true` when the
tenant's owner is on an internal e-mail domain (`NeoInternalTenant`, the same rule as the
*Currency Conversion* and *Accounting Calendar* KPIs; domains in
`etendo.go.kpi.internal.email.domains`). It is read on the `portal-kpi-telemetry` sender thread
through its own pool connection and cached per tenant, so it never touches the request's
transaction. The portal KPIs in etendo-kpis count only productive tenants (`tenant_type`) that are
not internal (Isa's criterion on ETP-6365); events sent before this property existed have no
`internal` and still count.

`type` is the portal document kind in lower case: `invoice`, `quotation`, `order`, `shipment`. A
credit note is an `invoice`: the portal kinds do not tell them apart, and the PO's invoice metric
counts every document of the invoice kind. App downloads are out of scope.

**Only after commit, once, never in the way.** The portal sites run after their own commit. An
app decision registers its event on the write's transaction (a Hibernate synchronization: sent on
`STATUS_COMMITTED`, never on a rollback), or on the batch's commit inside `/sws/neo/batch` and
`etendo_batch` (`NeoBatchScope.runAfterCommit`). Sending runs on one bounded background thread
(`portal-kpi-telemetry`, queue 1000, drop when full), once, no retry; the Mixpanel sink adds
`$insert_id` and `environment`. The download stamp runs after the PDF was streamed, so it never
delays the file; any failure is logged and swallowed. The usage events `portal.*` (`ETGO_USAGE_EVENT`)
are unchanged.

**Mixpanel recipes** (filter `environment = production`):

- **Primary — invoices downloaded from the portal:** unique-per-event count of
  `backend_portal_document_downloaded` where `type = invoice` ÷ count of
  `backend_portal_document_sent` where `type = invoice`, same period (target ≥ 30 % at 3 months).
  Monthly absolute: the numerator by month. Both events fire once per document, so plain event
  counts are document counts.
- **Secondary — quotations answered from the portal:** count of `backend_quotation_decided` where
  `source = portal`, broken down by `decision`, ÷ count of `backend_portal_document_sent` where
  `type = quotation` (target ≥ 20 %). Manual decisions (`source = app`) are excluded from the
  metric and kept for comparison.
- **Primary (KPI design, rule v1) — sessions with a value interaction:** count of
  `backend_portal_session_engaged` where `in_universe = true` ÷ count of `backend_portal_opened`
  where `in_universe = true`, same month (target ≥ 40 %). Breakdowns: `backend_portal_value_interaction`
  by `interaction`. Cross-check by SQL on `ETGO_PORTAL_SESSION` (`ENGAGED_AT IS NOT NULL` over the
  universe rows), which also recomputes the KPI if Mixpanel dropped events.
- **Counting the per-document session events:** `backend_portal_document_opened` and
  `backend_portal_pdf_downloaded` are deduplicated per (session, document) **in memory, per node**:
  two nodes (a deploy overlap) or a restart can repeat one. Report them as distinct
  `portal_session` (or distinct `portal_session` × `doc_type`), never as raw event counts. The
  stamp-backed events (`backend_portal_opened`, `…_value_interaction`, `…_session_engaged`,
  `…_etendo_click`) are exact across nodes.
- **Interest in Etendo (marketing):** count of `backend_portal_etendo_click` (by `reference`,
  `location`); sessions with any click: `ETENDO_CLICK_AT IS NOT NULL` on `ETGO_PORTAL_SESSION`.
- **Portal reach (marketing):** distinct `third_party` on `backend_portal_opened` = customers who
  opened the portal; count of `backend_portal_opened` = sessions, by `entry_doc_type` / `origin`.
  Sessions per account (marketing export): `backend_portal_opened` by `account_id` and month.
- **Portal emails by piece (marketing):** count of `backend_portal_email_sent` broken down by
  `piece` (and `doc_type` for `document_send`). Visits per email sent = `backend_portal_opened`
  ÷ `backend_portal_email_sent`, same period.
- **Rotating the email signing secret** (`etendo.go.email.documentDownloadTokenSecret`) changes
  every `third_party` pseudonym — the same customers count as new ones in the month of the
  rotation — and every public logo reference (logos in emails already sent stop loading).
- Per tenant: break down by `account_id`. The events carry no record id, so a document sent in one
  month and downloaded or answered in the next falls in different periods; read the ratio over
  windows long enough (a quarter) for that lag to wash out.

**Not implemented:** the common properties agreed on 2026-11-02 (`tenant_type`, `ad_user_id`,
`ad_client_id`, `etgo_account_id`), blocked on ETP-6228, as for the other KPI blocks.

## Bank Bounce-Pair KPIs (ETP-5581)

`BankBounceKpiTelemetry` (`schemaforge`) emits the events of the bounce-pair KPI (issue #15: the
acceptance rate of the bounce suggestions). **Flag-owned**: only reached with
`bank-bounce-suggestions` on (each action evaluates `BankBounceSuggestionsFlag` once; with it off the
actions answer 403 or skip the bounce groups and nothing here runs), so every event carries
`flag_enabled: true`. Best effort: building an event never throws into the action, and sending runs
on one bounded background thread (`bank-bounce-kpi-telemetry`, queue 1000, drop when full), so a
telemetry failure can never fail, slow or roll back a discard. A successful decision is handed to
`NeoBatchScope.runAfterCommit` once the discard is flushed (sent at once outside a batch, after the
batch commits inside one); a refused action rolls back and emits no `discarded`. `failed` and the
panel's `unchecked` describe no write and are sent at once.

**Legal rule.** No line id, amount, counterparty or statement text: the only identifier is
`account_id` (the account's `AD_Client_ID`).

**What was proposed** comes from the action's own detection (`BankBouncePairService.Detection`,
the same detection `autoMatch` and `pendingLines` run), never from the client: a pair the request
names is matched to the detected pair whose bounce is one of its lines and whose original, or one
of whose candidates, is the other.

`backend_bank_bounce_pair_decided` — one decision on one pair.

| Property | Value |
|---|---|
| `account_id` | tenant `AD_Client_ID` |
| `detection_signal` | primary signal as detected: `pis_link` > `return_text` > `counterparty` (the chosen candidate's for an ambiguous pair, the preferred candidate's while none is chosen); absent for a pair with none |
| `signals_count` | how many of the three signals the pair met |
| `confidence` | `high` / `review` **as proposed** (an ambiguous pair, and any pair detection did not propose, is `review`) |
| `ambiguous` | detection left the original for the user to choose |
| `adjacent` | statement adjacency chose the original (or the two candidates) |
| `preselected` | the pair came checked (proposed `high`) |
| `decision` | `discarded`, `unchecked`, `sent_to_panel`, `failed` |
| `surface` | `modal` (`applySuggestions`, also when an agent calls it) / `panel` (`discardPair`, `dismissPair`) |
| `chosen_among_alternatives` | the user discarded one candidate of an ambiguous pair (`discardPair`, an `applySuggestions` `bouncePair` group naming a candidate — the modal's *Excluir*, ETP-6359 — or `dismissPair` naming the candidate) |
| `channel` | `mcp` for an MCP tool call or MCP batch, else `ui` (the server cannot tell the SPA from another REST client) |
| `flag_enabled` | always `true` |
| `internal` | boolean, the tenant owner is on an internal e-mail domain (`NeoInternalTenant`); added to all three bounce events on the sender thread |
| `ai_assessed` | ETP-6359: the AI second layer had assessed the rejection (an assessment was in the cache). Only when the AI assessed this rejection (a valid assessment is in the cache), always `true` then |
| `ai_probability` | ETP-6359: 0-100, the percentage the AI gave the outflow the user chose; absent when no outflow was chosen or it was not assessed |
| `ai_recommended` | ETP-6359: the AI recommended an outflow for the rejection |
| `ai_recommendation_accepted` | ETP-6359: only when `ai_recommended`: the decision is `discarded` and the outflow discarded is the recommended one |

The `ai_*` properties are added only with `bank-bounce-suggestions` on (every event here is), on the
`ui` channel, and only for a rejection the AI actually assessed. With no assessment (no key, backed
off, over the cap, never asked, invalid answer, expired) the event is identical to ETP-5581's, as is
every MCP event. They are computed from the detection and the
AI cache (`BankBounceAi.facts`), never by calling the model, and carry no id, amount or text (the
allowlist drops anything else; `ai_probability` is bounded 0..100). `preselected` and `confidence`
keep their meaning: they describe what the deterministic detection proposed.

When it is emitted:

- **`applySuggestions` (surface `modal`)**, once the call succeeded: one per `bouncePair` group —
  `discarded`, or `failed` when its discard was refused with a 409 (a line already reconciled,
  discarded or taken by an earlier group of the call...; a malformed group emits nothing) — then
  one per entry of the optional body key `bounceDecisions: [{groupKey, decision}]`
  (`unchecked` / `sent_to_panel`): the SPA's report of the pairs it SHOWED and did not apply.
  `groupKey` is the `autoMatch` group's; it is resolved through the call's detection, read before
  the transaction groups take their lines. An unknown key, an unknown decision, a repeated key or
  the key of a pair applied in the same call is ignored, never an error. An agent (MCP) cannot
  send `bounceDecisions` (it is not in the agent contract). Instead, **when its call applied at
  least one `bouncePair` group**, every detected **preselected** pair (`high`, never ambiguous) it
  left out — not among its groups, and with no line taken by any group of the same call, transaction
  groups included — is an `unchecked` decision (surface `modal`, channel `mcp`), counted in the
  summary (`pairs_shown`, `pairs_unchecked`, `preselection_changed`). An MCP call that applied no
  bounce-pair group did not look at the bounces and sends no bounce event at all. The SPA path does
  not infer anything: it reports what it showed in `bounceDecisions`.
- **`discardPair` (surface `panel`, UI or MCP)**: `discarded` after the discard; `failed` on a 409.
- **One rule for `failed`, modal and panel:** every 409 refusal of a pair is `failed`; it carries
  the proposal properties (`detection_signal` … `chosen_among_alternatives`) when the action's
  detection sees the pair, and only `account_id`, `channel`, `flag_enabled`, `decision`, `surface`
  when it does not (e.g. a line reconciled meanwhile). A malformed request (400 / 404) emits
  nothing. `failed` never counts in the KPI.
- **`dismissPair` (surface `panel`, UI only)**: `unchecked` — the panel's *No es un rechazo*. The
  rejection line is marked as not a rejection (`EM_ETGO_Bounce_Dismissed`), so the pair is not
  proposed again; a repeated call on a pair already dismissed sends nothing, so each dismissal counts
  once. Its undo (`restoreBounceSuggestion`) sends no event. Before the DAL maps the column the
  call only records the decision, as it did before the mark existed.

A pair discarded that detection did not propose (sent through the API or the MCP) still emits
`discarded`, with the signals of its two lines, `review`, `preselected: false` and
`ambiguous: false`: every discard that `restorePair` can undo has its decision.

`backend_bank_bounce_pair_restored` — `restorePair` restored a **linked pair** (a line whose
`EM_ETGO_Bounce_Pair_Line_ID` points to a counterpart that points back). A line restored alone
(discarded on its own in Classic, or a one-sided link) emits nothing.

| Property | Value |
|---|---|
| `account_id` | tenant `AD_Client_ID` |
| `detection_signal` | stored `EM_ETGO_Bounce_Signal` (absent when null) |
| `confidence` | stored `EM_ETGO_Bounce_Confidence` (`high` only for a pair detection proposed exactly as high) |
| `preselected` | `confidence == "high"`: the pair came preselected, so the KPI can subtract it from the preselected discards |
| `days_since_decided` | **UTC calendar days** between `EM_ETGO_Bounce_Discarded` and the restore (a discard at 23:59 UTC restored at 00:01 UTC is 1), computed in the backend; the collector subtracts it from the restore's UTC day to get the decision's UTC day. Never negative |
| `channel`, `flag_enabled` | as above |

`backend_bank_bounce_suggestions_applied` — once per `applySuggestions` that decided at least one
bounce pair (applied or reported in `bounceDecisions`).

| Property | Value |
|---|---|
| `pairs_shown` | pairs decided in the call (every decision event above, `failed` included) |
| `pairs_discarded`, `pairs_unchecked`, `pairs_sent_to_panel` | per decision (`failed` = shown − the three) |
| `preselection_changed` | a preselected pair was unchecked or sent to the panel, or a non-preselected pair was applied |
| `account_id`, `channel`, `flag_enabled` | as above |

**Known gap — a discard saved before a later failure of the same call.** `applySuggestions`
discards its bounce pairs first, then matches the transaction groups; Core's matching services
commit mid-flow. If the final `processReconciliation` then fails, the call answers an error and
`finish` is never reached, so the bounce discards already committed get **no** `decided` event
(and no summary). Rare; a later `restorePair` of such a pair then sends a `restored` with no
matching decision, which can only lower the KPI's `P_discarded − P_restored` for that day.

Example (`backend_bank_bounce_pair_decided` as submitted to Mixpanel):

```json
{"event": "backend_bank_bounce_pair_decided", "properties": {
  "token": "…", "distinct_id": "neo-backend", "time": 1793700000,
  "account_id": "4028E6C72959682B01295A070852010D", "channel": "ui", "flag_enabled": true,
  "detection_signal": "pis_link", "signals_count": 2, "confidence": "high", "ambiguous": false,
  "adjacent": false, "preselected": true, "chosen_among_alternatives": false,
  "decision": "discarded", "surface": "modal",
  "environment": "production", "$insert_id": "3f0c2b9e8d7a4c1b9e6f5a4d3c2b1a09"}}
```

## Remittance SEPA File KPIs (ETP-6247)

`backend_remittance_file_generated` — a remittance's SEPA file was downloaded («Descargar fichero»,
`downloadFile`). The file is generated on every download and never stored, so the event counts
downloads; «Confirmar» (`confirm`) only checks the file and emits nothing. Emitted by
`RemittanceFileTelemetry`, only with `sepa-remittances` on, through `NeoBatchScope.runAfterCommit`,
on one bounded background thread. The event is handed off **as soon as the action succeeds,
before the request's own commit** — the same as the bounce-pair KPIs —, so a commit that failed
afterwards would still have emitted it. A download is refused inside a batch (422
`ETGO_RemittanceFileDownloadInBatch`), so it always emits right after the action. A refused action
(any 4xx/5xx) emits nothing.

| Property | Value |
|---|---|
| `account_id` | the tenant (`AD_Client_ID`) |
| `direction` | `AR` (collection, CORE) or `AP` (payment, SCT) |
| `invoice_count` | distinct invoices of the remittance's active lines |
| `channel` | `ui` or `mcp` (`NeoWriteChannel`, as the bounce KPIs) |
| `flag_enabled` | always `true` |
| `scheme` | `CORE` or `B2B` (collection: `REM_REMITTANCE.DD_SCHEME`, `CORE` when unset) or `SCT` (payment); omitted when it cannot be read |
| `role_groups` | list, see *Payload Safety*; omitted when no role can be read |
| `internal` | boolean, tenant owner on an internal e-mail domain (`NeoInternalTenant`); read on the sender thread, `false` when it cannot be read, as the other KPI events |
| `ad_user_id`, `ad_client_id`, `etgo_account_id`, `tenant_type` | the common identity (see *Common identity on every event*), captured on the request thread before the send is handed to the sender thread; the remittance KPI counts distinct `ad_user_id` |

No record id, document number, amount or name.

## Currency Conversion KPIs (ETP-6365)

The success metric of «Conversión de divisas» (issue etendo-ai#202): the share of the manual
currencies created in a month that get at least one completed sales or purchase invoice in that
currency within 30 days of their creation. Universe: accounts with `currency-conversion-v2` on.
The collector joins the second event to the first by (`account_id`, `currency`), so both carry the
currency as the **same string**: the ISO code, trimmed and upper-cased. Counts only — no amount,
rate, document number or record id is ever sent.

Both are emitted by `CurrencyConversionKpiTelemetry` (`com.etendoerp.go.schemaforge`), with the
pattern of `RemittanceFileTelemetry`: the properties and the common identity are read on the
request thread, the send goes through `NeoBatchScope.runAfterCommit` (inside a batch, after the
batch commits; outside, right after the action succeeded and **before the request's own commit**,
best effort), on one bounded background thread (queue 1000, dropped when full). Telemetry never
throws into the request; its SQL reads run under a savepoint.

`backend_manual_currency_created` — a manual currency was created («Nueva divisa»,
`createManualCurrency` of `conversion-rates/conversionRate`), on any channel (window popup, REST,
MCP). Called by `ConversionRateWriteActions` once the rate and its inverse are written. Never for
`createManualRate`, `updateManualRate`, a delete, `previewManualRate` or a refused action. The
action is gated by `currency-conversion-v2`, so `flag_enabled` is always `true`.

| Property | Value |
|---|---|
| `account_id` | the tenant (`AD_Client_ID`) the rate was written for |
| `currency` | ISO code of the new currency (e.g. `CHF`) |
| `channel` | `ui` or `mcp` (`NeoWriteChannel`, as the bounce and remittance KPIs) |
| `flag_enabled` | always `true` |
| `role_groups` | list, see *Payload Safety*; omitted when no role can be read |
| `internal` | boolean, the tenant owner is on an internal e-mail domain (`NeoInternalTenant`, the rule of *Accounting Calendar KPIs*), read on the sender thread |
| `ad_user_id`, `ad_client_id`, `etgo_account_id`, `tenant_type` | the common identity, captured on the request thread |

`backend_foreign_currency_invoice_completed` — a sales or purchase invoice (`C_Invoice`) whose
currency differs from its organization's currency (`OBCurrencyUtils.getOrgCurrency`, else the
client's) was completed through NEO, on any channel (REST, MCP, batch) and by any path: the header
`documentAction` `CO` of `sales-invoice` / `purchase-invoice`, and the create-and-complete flows
(`CreateDraftInvoiceHandler` from an order, shipment or quotation, `CreatePurchaseInvoiceHandler`,
the invoice inbox confirmation). All of them complete through `InvoiceCompletionService`, which is
the **single emission point**: it reads the status right before the completion process and calls
`CurrencyConversionKpiTelemetry.invoiceCompleted` once after it, so one completion is one event
and no path can emit twice. It is emitted only when that completion moved the invoice into `CO`
(the stored status was not `CO` before, the process answered below 400 and the stored status is
`CO` afterwards), so a draft save, a void, a failed or refused completion and a re-run on a
completed invoice send nothing; and only when `currency-conversion-v2` is on for the account
(`CurrencyConversionV2Flag`, the evaluation the gate uses, memoized once per batch).

**Returns and credit notes are excluded**, whichever path completes them (the return flows of
`ReturnInvoiceSupport` included). The criterion is the invoice's document type, by the rule that
gives an invoice the `RECTIFICATIVA` subtype (`arInvoiceSubtype` / `apInvoiceSubtype`):
`SalesInvoiceHeaderHandler.isRectificativeDocType` (rectificative type, `ARC`, `ARI_RM`) and
`PurchaseInvoiceHeaderHandler.isRectificativeDocType` (rectificative type, `APC`, `API` with
`IsReturn`), plus `RectificativeSupport.isCorrective` (`IsReturn` or rectificative). Limitation: in a
deployment without the SIF module (no `EM_Etsg_Isrectificative` column) a return invoice built on
a plain `ARI`/`API` type with `IsReturn = 'N'` cannot be told apart from a normal invoice and is
counted.

| Property | Value |
|---|---|
| `account_id` | the tenant (`AD_Client_ID`) of the invoice |
| `currency` | ISO code of the invoice currency |
| `invoice_type` | `sales` (`IsSOTrx = 'Y'`) or `purchase` |
| `currency_origin` | `auto` when the currency is downloaded automatically for the organization currency (`ConversionRateHandler.autoCurrencyIds`, the set `currentRates` labels `AUTO`), else `manual` |
| `channel` | `ui` or `mcp` |
| `flag_enabled` | always `true` |
| `role_groups` | list, see *Payload Safety* |
| `internal` | boolean, as in `backend_manual_currency_created` |
| `ad_user_id`, `ad_client_id`, `etgo_account_id`, `tenant_type` | the common identity, captured on the request thread |

Use `internal = false` to leave internal tenants out of the KPI.

## Invoice Inbox KPI (ETP-6051, processing time ETP-6615)

`InvoiceInboxTelemetry` (`schemaforge`) emits ONE event, `backend_invoice_inbox_document_confirmed`, from
`InvoiceInboxConfirm` after the confirmation committed, only on the document's first transition to
`CONFIRMED` (an `alreadyConfirmed` answer and a failed confirm send nothing). It is sent on one bounded
background thread (queue 1000, dropped when full), once, with no retry, and never throws into the request. The
`ETGO_INCOMING_DOCUMENT` row is the source of truth; the event is a projection.

| Property | Value |
|---|---|
| `adjusted` | boolean, the `ADJUSTED` flag the document carried (the confirm never writes it) |
| `account_id` | the tenant (`AD_Client_ID`) |
| `extraction_seconds` | Double (one decimal, 0-86400): from the upload until the document leaves `PROCESSING` (pending review or error), summed over its runs, reprocesses included; it includes the wait in the queue and the waits between retries |
| `review_seconds` | Double (one decimal, 0-86400): the person's active time (review panel, share of the upload, share of the confirmation) |
| `processing_seconds` | Double (one decimal, 0-86400): `extraction_seconds + review_seconds` |
| `ad_client_id`, `account_id` | the tenant; `account_id` is the transition alias of `ad_client_id`, same value (it is also set by `InvoiceInboxTelemetry`) |
| `ad_user_id`, `etgo_account_id`, `tenant_type` | the common identity (ETP-6228), captured on the request thread (`NeoTelemetryService.captureIdentity(clientId, null)`, handed to the sender thread). Each part is present **only when it resolves**: `ad_user_id` when the session user is not the system user; `etgo_account_id` when the client's owner account is found; `tenant_type` (`demo` / `productive`) when the isolated lookup of the client's environment answers within its timeout (otherwise the event goes without it, so a few events lack it) |

**`internal` is NOT sent by this event.** `InvoiceInboxTelemetry` does not set it and the common identity does
not include it (the `internal` flag is set only by the emitters that call `NeoInternalTenant`, such as
`AccountingKpiTelemetry`). A Mixpanel filter `internal != true` on this event therefore matches every event
(null-safe) and does not exclude internal tenants; staff and demo tenants are counted.

The three `*_seconds` travel **all or none**: only when every one is known and within 0-86400 (the
allow-list and the numeric bounds of `NeoTelemetryService` drop an out-of-range value silently, so
`InvoiceInboxTelemetry` omits the three instead of sending a partial set). A document created before the
columns existed was never measured (`NULL`) and its event carries no times. They are not `durationMs`
(milliseconds, other semantics). The extraction clock follows the ticket's definition: it starts at the upload (or at the reprocess request) and
stops when the document leaves `PROCESSING`, so it INCLUDES the wait in the queue behind other documents and the
backoff between retries (a release for a retry does not stop it; the worker's claim does not start it). The queue
wait is visible separately only in the `inbox-timing` log (`queue_ms`). A row whose values exceed the
0-86400 s bound (for example a document that stayed in `PROCESSING` over a weekend outage) keeps them in the row, but its
confirmed event is sent WITHOUT the three properties (all-or-none), so the KPI leaves out exactly the
slowest cases (a debug log line records it). No record id, file name or amount. The times are frozen once by
`InvoiceInboxTiming.freezeAtConfirm`; see `docs/neo-headless.md` (Invoice inbox, Processing time).

### Invoice inbox worker timing log (ETP-6615)

`InvoiceInboxProcessor` logs ONE INFO line per processed pass (`com.etendoerp.go.schemaforge.InvoiceInboxProcessor`
logger), with no names, amounts or file names:

```
inbox-timing doc=<id> pass=<n> queue_ms=<m> ocr_ms=<m> attempts=<k> match_ms=<m> persist_ms=<m> result=<PENDING_REVIEW|ERROR|released|skipped>
```

It splits a document's latency into the wait for a worker (`queue_ms`), the OCR call (`ocr_ms`, `attempts` calls: 0
when the stored extraction was reused), the matcher (`match_ms`) and the final write (`persist_ms`).
`queue_ms=-1` means it could not be told (a retry made runnable by another node). `released` is a pass that
gave the row back for a retry or for the sweeper (`docs/neo-headless.md`, Invoice inbox, Processing). Two more
INFO/WARN lines come with it: `Invoice inbox: N worker thread(s), queue of 200` once at worker creation, and a
WARN per OCR failure that will be retried (`timeout` or `error`, with the delay). Worker count and OCR budget are
configurable (`etendo.go.invoiceinbox.workers`, `etendo.go.invoiceinbox.ocr.budgetSeconds`; read once, a Tomcat
restart applies them).

## Adding Authoritative Backend KPIs

Use `NeoTelemetryService.emit()` from a `NeoHandler.afterHandle()` hook only
when the backend is the authority for the fact being measured.

Example:

```java
telemetryService.emit(NeoTelemetryEvents.BACKEND_ASSET_CREATED, Map.of(
    "kpiId", "kpi_adopt_fixed_asset_from_purchase_invoice",
    "module", "fixed_assets",
    "source", "purchase_invoice",
    "entity", "asset",
    "entityType", "fixed_asset",
    "channel", "purchase_invoice",
    "operation", "create",
    "status", "success",
    "value", 1));
```

Keep window-specific decisions inside the corresponding `NeoHandler`; do not
add window-specific logic to generic services.

## Sign-in throttling log (ETP-6781)

`EtendoGoJwtServlet` writes one `WARN` line each time the password sign-in limiter starts a lock or
a block (`POST /sws/go/session`, `POST /sws/go/login`):

```
Login throttled: scope=account key=r***@corp.com lockSeconds=30
Login throttled: scope=ip key=203.0.113.7 lockSeconds=900
```

`scope=account` carries the masked email (`maskEmail`, never the full address); `scope=ip` the client
address. It is written once per lock or block start (an IP block only when its 20th slot is kept as a failure or refusal), not per refused request, so a spike of these lines is
the signal for the failed-login alert and it cannot flood the log. Behavior: `docs/onboarding-flow.md`,
section "Sign-in throttling (ETP-6781)".

follow-up: Alert on spikes of throttled GO sign-ins

## Current Sink

The default sink writes redacted structured logs. A Mixpanel sink should be a
separate change after the runtime configuration contract is decided.

Required before a Mixpanel sink:

- Confirm the exact `AD_SysConfig` key names.
- Store project token and endpoint in runtime configuration, never in source.
- Add tests for disabled config, provider failures, and no-secret logging.

## SQL Integrity Jobs

`ETGO_KPI_CHECK` is not part of this change. It requires full AD model and
sourcedata registration, UUID generation through the project tooling, entity
generation, and `export.database` from the Etendo root.
