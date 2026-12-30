# NEO declarative validation (ETP-4558)

NEO enforces per-field `validation` constraints on every write channel, before any customization
(`NeoHandler`) or persistence runs:

| Channel | Where the check runs |
|---|---|
| REST `POST`/`PUT`/`PATCH` `/sws/neo/{spec}/{entity}` | `NeoWritePreflight`, after the update target guard |
| REST `/sws/neo/batch` and MCP `etendo_batch` (creates) | `NeoWritePreflight`, per operation (`BatchService.createRecord`) |
| MCP `etendo_create` | `McpToolRouter.handleCreate`, after the method gate and the parent check, before the reference checks |
| MCP `etendo_update` | `McpToolRouter.handleUpdate`, after the target guard and the scope check, before the reference checks |

All four call the same `NeoDeclarativeValidation.refusalFor(sfEntity, adTab, body)` on the fields
as the caller sent them. No entity-specific code is involved.

## Source of the constraints
`ETGO_SF_FIELD.MCP_CONFIG`, section `validation` (field level), registered in `McpConfigSections`.
schema_forge's `push-to-neo` writes it (`upsertField`, `cli/src/neo-writer.js`), merged with any other
section; a field with no constraints clears it:

```json
{ "validation": { "required": true, "minLength": 1, "maxLength": 60, "minimum": 0, "maximum": 100,
                  "format": "email", "enum": ["A","B"], "allowedSchemes": ["https"] } }
```
This is the object `schema_forge_core` publishes per field in the contract. Keys NEO does not know
(a newer contract) are ignored and logged once; they never make the field's other `MCP_CONFIG`
sections unusable. A wrongly typed known key makes the section unusable: it is skipped and logged
(never half-applied). An unknown `format` is not enforced (logged once). The rules are read in admin
mode, since `ETGO_SF_FIELD` is system-level metadata.

A constraint is enforced only once it is in this module's `ETGO_SF_FIELD.xml`: a contract change
reaches NEO through `npx sf-push-neo <spec>` followed by `./gradlew export.database`, and the XML diff
is committed here. Until then the contract shows the constraint and NEO ignores it (ETP-6817: sales
order, quotation and purchase order lines accepted a discount of 150). schema_forge's
`make check-neo-validation-drift` compares each contract field's `validation` with the exported one;
it runs in the Offline Regen Check workflow of both repos, fails for the windows in its
`ENFORCED_SPECS` list and only reports the rest.

The parsed rules are cached per entity in `McpConfigCache` (key `validationRules:<entity id>`) and
dropped by `McpConfigInvalidationObserver` when the entity or any of its fields is saved, plus the
cache's own freshness ceiling for changes that bypass the DAL.

Two constraints of the contract are not applied, by structure (generic AD metadata, never by entity):
- `required` on a field with a configured default (SF field or AD column default): the server fills it.
- `minLength`/`maxLength` on a column that is not text (number, date, boolean, reference). The
  contract derives `maxLength` from `AD_COLUMN.FIELDLENGTH`, which there is a storage size (an
  amount's 22, a date's 10, an FK's 32), not a count of characters the client types.

## Semantics
- `required`: a field that is **sent** must not be empty (`null` or blank), on every method. An
  **omitted** field is never refused by this check: on PUT/PATCH it is unchanged, and on POST the
  server may still fill it (document sequence, default, session value, parent link, callout). The
  create path checks the required fields after that resolution and before saving
  (`NeoMandatoryFieldValidator`, ETP-3894), answering `MISSING_REQUIRED_FIELDS` (REST) or the MCP's
  missing-mandatory refusal; judging omission before it would refuse writes the server completes.
  A REST update that empties a mandatory field with no declared `required` is refused by the same class
  when the record holds a value (ETP-6929, `neo-headless.md` §4.12.41).
  The audit columns (`Created`, `CreatedBy`, `Updated`, `UpdatedBy`) are never reported missing,
  matched by column name even when the DAL does not flag the property as audit: the authenticated
  DAL context supplies them, never the client.
- Other constraints apply only to a sent, non-null value. `0` and `false` are values.
- Length counts UTF-16 code units, as the contract documents. A number or boolean sent for a text
  field is measured as its text (a postal code sent as `28001`); an object or array is `INVALID_TYPE`.
- A numeric `enum` compares numerically. Range checks accept numbers and numeric strings.
- Field found under its API key or DAL property name. Sent under both, each code is reported once.
- Formats: `email`, `uuid`, `date` (yyyy-MM-dd), `uri` (absolute) and `url` (absolute, with a host).
- Fields without a `JAVA_QUALIFIER` (contract name equals the AD column) are enforced under the
  column's DAL property name; a field with constraints and no resolvable key is logged at error level.
- Not included and read-only fields carry no rules. Unknown / non-exposed fields keep the existing
  `NeoFieldFilter` handling (silently dropped; covered by `NeoFieldFilterTest`).
- Batch: `BatchService` supports creates (`POST`, create semantics) and deletes, so there is no batch
  update. A batch is atomic: one invalid record fails the batch (`failedAt`) and nothing is persisted.
- Import: NEO has no generic row-import endpoint (the bank-statement import is a handler action with
  its own file parsing), so there is nothing to route here.

## Error contract
REST, HTTP 400:
```json
{"error":{"code":"VALIDATION_FAILED","message":"Validation failed","status":400,
  "fields":{"etgoEmail":[{"code":"INVALID_FORMAT","format":"email"}]}}}
```
MCP: the same `code` and `fields`, in the MCP error envelope every refusal uses (flattened by
`McpHookExecutor.neoResponseToMcpResult`: `{"code":"VALIDATION_FAILED","fields":{…},"status":400,
"error":…,"detail":"Validation failed"}`, `isError: true`). Declared in `neo-headless.md` §4.12.9.

Codes: `REQUIRED`, `INVALID_TYPE`, `TOO_SHORT`, `TOO_LONG`, `BELOW_MINIMUM`, `ABOVE_MAXIMUM`,
`INVALID_FORMAT`, `INVALID_ENUM`, `DISALLOWED_SCHEME`. Values are never echoed or logged (the refusal
log names entity, fields and codes only).

## Request size
The container's `maxRequestSize` only bounds multipart requests, so every JSON body is read through a
capped reader: 16 MB (`NeoRequestBodyParser.MAX_JSON_BODY_BYTES`), checked by `Content-Length` and
while reading, before anything parses it.

- `/sws/neo`: `NeoRequestBodyParser.readRequestBody` — CRUD writes (`NeoCrudHandler`), `/batch`,
  actions (`NeoSubEndpointDispatcher`), callouts, process and report specs, the small built-in
  endpoints (fiscal models, filter presets, email contracts) and the remittance callout. An oversized
  body answers HTTP 400 `{"error":{"code":"REQUEST_TOO_LARGE","message":"Request body too large
  (limit 16 MB)","status":400}}` on the CRUD, batch, action, callout and process paths and on any
  path that lets it reach `NeoServlet`; the built-in endpoints answer their usual 400 with the same
  message.
- `/mcp`: `McpServlet` applies the same cap to the JSON-RPC body: JSON-RPC `-32600`, HTTP 400.

Why 16 MB: the only JSON caller that carries a file is the bank-statement import/preview action
(`contentBase64`). The largest file the platform accepts anywhere is 10 MB (`NeoAttachmentPolicy`;
images, also 10 MB, are uploaded raw through their own endpoint, not this reader). Base64 makes it
13.3 MB, so the cap leaves room for the envelope while still bounding what a client can make the
server buffer.
