# ETP-6361 — Invoice Inbox backend contract (list, discount, reprocess, duplicates)

Base: `/sws/neo/invoice-inbox`. All endpoints keep the existing flag/role gate (`feature_disabled` 403,
`access_denied` 403) and the NEO error envelope `{error:{code,message,details?,hints?}}`.

## 1. Listing (`GET /header`)

Unchanged route and paging (`_startRow`, `_endRow`, `_noCount`, `criteria`, `_extraProperties`).

### 1.1 Order (`_sortBy`)

`_sortBy` = comma-separated API keys, `-` prefix = descending, e.g. `-created` or `status,-created`.
Sortable keys: `fileName`, `source`, `sender`, `created`, `businessPartner` (sorts by what the Proveedor
column shows: linked vendor name, else `extractedName`), `extractedName`, `orderReference`,
`invoiceDate`, `grandTotalAmount`, `status`, `errorCode`. An unknown key is ignored.

Server rules that ALWAYS apply (the client sends nothing special):

1. `PROCESSING` rows first (whatever the sort and the filter).
2. The requested sort next. Rows whose sort value is EMPTY (null, or blank text) go LAST, in both
   directions (asc and desc).
3. Tie-breakers: `created` desc, then `id`.
4. No `_sortBy` = `-created`. `ERROR` is NO LONGER first: drop the two-stream hack in `fetchStreamPage`;
   "Todas" is one request `status inSet [PROCESSING, PENDING_REVIEW, READY, CONFIRMED, ERROR]` (or no status
   criteria + `status <> DISCARDED`, i.e. inSet of the five).

`totalRows` is exact on every page of this list (do not rely on `_noCount` estimates).

### 1.2 Filters (standard `criteria`, nothing new to send)

* Upload date ("Fecha de carga"): the property is **`creationDate`** (NOT `created`: `created` is only a
  response/sort alias and a `created` criterion is silently ignored). Date-only values; the upper bound is
  inclusive for the whole day:
  `[{"fieldName":"creationDate","operator":"greaterOrEqual","value":"2026-12-02"},{"fieldName":"creationDate","operator":"lessOrEqual","value":"2026-12-04"}]`
* Origen: `source` `equals` (`UPLOAD` | `EMAIL`) and/or `sender` `iContains` (sender e-mail).
* Vendor: `businessPartner` `equals` `<bpId>` (linked vendor; fine on its own or ANDed, never inside an `or`). Unlinked documents show `extractedName`;
  match them with `extractedName` `iContains`.
* Free text: one AdvancedCriteria with `or` across `fileName`, `extractedName`, `extractedTaxID`,
  `orderReference`, `sender`, `businessPartner$_identifier` (all `iContains`):
  `{"_constructor":"AdvancedCriteria","operator":"or","criteria":[...]}`. `criteria` accepts either an array
  (implicit AND) or one AdvancedCriteria object. To AND the text search with the status filters, wrap
  everything in one AdvancedCriteria `and`.
  The server rewrites the `businessPartner$_identifier` `iContains`/`contains` leaf before the query runs
  (core joins the vendor with an INNER join for it, and for ANY criterion on `businessPartner`, which drops every
  document that has no vendor yet from the `or`): it becomes `id inSet [ids of the readable documents whose linked
  vendor's name, search key or tax id contain the text]` (the newest 5000 matches, text bound as a parameter). The
  lookup only counts documents in the statuses the request restricts the whole list to (a `status` `equals` /
  `inSet` leaf at the top level or inside an `and`; without one, every status but `DISCARDED`), so one heavy vendor's
  documents in other tabs cannot push an older pending one out. The client
  sends the leaf exactly as above; do NOT send `businessPartner` criteria inside an `or` (they join too).

### 1.3 Payload

Rows already carry `source`, `sender` and `created` (ISO with offset) — nothing to add, `sender` is served now.

## 2. Reprocess — `POST /sws/neo/invoice-inbox/reprocess`

Request: `{"ids": ["<rowId>", ...]}` — 1 to 20 distinct ids (duplicates are collapsed).

Whole-request refusals (nothing is queued): 400 `invalid_request` (no body / no `ids` / not strings),
400 `too_many_documents` (the message states the maximum and the number sent), 403 `feature_disabled`, 403 `access_denied`.

200 body: `{"queued": n, "skipped": m, "results": [{"id", "outcome", "status", "reason"?}]}` in request order.

* `outcome: "queued"` — the row is now `PROCESSING` (lease cleared, attempts reset, `errorCode` cleared) and the
  background worker re-reads the file with ONE new OCR call, re-matches and finishes in `PENDING_REVIEW` or
  `ERROR` as on a first upload. The SPA must poll PROCESSING rows (already does). While PROCESSING the row
  cannot be opened (`review` answers 409 `processing`).
* `outcome: "skipped"` with `reason`: `processing` (already being read), `confirmed`, `discarded`,
  `not_found` (also another tenant's id), `org_not_allowed` (organization the role cannot write).
  `status` is the status the row has (absent for `not_found`).
* Reprocessable statuses: `PENDING_REVIEW`, `READY`, `ERROR` (any error code).

Manual edits are PRESERVED (user-changed values are re-applied on top of the new reading); `adjusted` stays
sticky; a `READY` row comes back as `PENDING_REVIEW` with `reviewed=false`. If the new OCR call fails the
row ends `ERROR` (`UNREADABLE` / `SERVICE_FAILURE`) with the previous edits kept in `CURRENT_DATA`.

A row that never had a reading (`UNREADABLE` / `SERVICE_FAILURE` leave `EXTRACTED_DATA` empty) and whose data the
user typed by hand on the empty skeleton is reprocessed against the EMPTY document as baseline: everything typed
(number, date, discount, vendor, lines) is kept over the new reading.

Known limitation: the baseline (what an edit is measured against) is rebuilt at reprocess time with TODAY's
matcher and catalog from the previous reading. If vendors, products, taxes or the matching rules changed since the
first reading, the differences are treated as the user's edits and carried over the new reading. The exception is
`new` vendors / products: one only the matcher left as `new` (the vendor did not exist then) is re-matched by the new
reading; one the user asked for (`apply` `newVendor` / `newProduct`, stored with `userCreated: true` inside
`header.vendor` / the line's `product`) is kept. The SPA ignores the marker.

## 3. Global discount

* Stored in `CURRENT_DATA`: `document.header.discount` — percent `0..100` (4 decimals); the key is absent
  when there is none. Served by `review` and by the `apply` answer (`document.header.discount`).
* OCR: new extraction keys `global_discount_percent` / `global_discount_amount`; the server derives the percent
  (printed percent wins; an amount becomes `amount / (net of the lines before this discount) x 100`, 4 decimals,
  HALF_UP). Always active, no toggle.
* Edit: `POST .../{id}/action/apply` with `{"updated": "<token from review>", "operations": [{"op":"setHeader","discount": <number|null>}]}` (null or 0 removes it; the operation can be combined with any other).
  Valid range **0 to 100 inclusive** (the one of the invoice/order windows: the total-discount % input clamps
  to `[0,100]`). Out of range, negative, not a number, NaN -> **422**
  `{"error":{"code":"invalid_discount","message":"The discount must be between 0 and 100 %.","field":"discount","min":0,"max":100}}`
  (the extras `field`, `min`, `max` are members of the `error` object itself, as for every `apply` refusal)
  and NOTHING is persisted (the whole request is atomic). SPA message (i18n key to add on its side):
  "El descuento debe estar entre 0 y 100 %".
* A changed value marks the document `adjusted` (sticky).
* OCR value out of range (e.g. 150 %, negative): kept as read in `header.discount`, and the document goes to
  `ERROR` / `MISSING_FIELDS` with `validation.missing` containing `"discount"` (SPA label for this code:
  "Descuento fuera de rango (0-100 %)"). Fixing it with `setHeader` moves the row back to `PENDING_REVIEW`.
* Totals (the SPA twin must apply the same formula): per group of lines with the same effective tax rate and
  rounding mode (`D`/`L`): `D = round(sumNet x pct / 100, scale)` (HALF_UP), `base' = sumNet - D`;
  `D` mode tax = `round(base' x rate / 100, scale)`; `L` mode tax = `sum(round(lineNet x rate/100)) - round(D x rate / 100)`.
  Lines with no rate are NOT discounted (as `TotalDiscountService`, which skips lines without tax). Document
  total = `sum(base') + sum(tax)`; `totalAmount` (when it follows the lines), the list `grandTotalAmount` and the
  mismatch banner all use it. Shared cases: `globalDiscount` entries in the totals fixtures (section "Fixtures").
* Confirm: sets `etgoTotalDiscount` on the created invoice and calls `TotalDiscountService.recalculate`
  before completing (same as completing a purchase invoice with a total discount).

## 4. Duplicate warning on open

`GET .../{id}/action/review` now recomputes `document.header.duplicate.inbox` (and the `duplicate_in_inbox`
notice) at read time with a single bounded query (max 50, excludes `DISCARDED`, limited to the role's readable
organizations). Nothing is written. A later discard of the other row removes the warning on the next open.

## 5. Purge of discarded documents

No API. Log Clean Up (`OBULOG_CONFIG`, table `ETGO_INCOMING_DOCUMENT`, column `DISCARDED_AT`, 90 days,
`status = 'DISCARDED'`) deletes the whole row and its attachments. Nothing to show in the SPA.

**Operations:** the purge never runs by itself. An administrator must schedule the `Log Clean Up` process (Process
Request, system administrator role, a recurring timing such as daily). Without that request discarded documents are
never purged. The 90 days are in the `OBULOG_CONFIG` row (`OLDER_THAN`); the list does NOT serve them, so the SPA
keeps its own constant for the "Se eliminará el ..." date.

## 6. Vendor selector: tax id and city per option

`GET /sws/neo/purchase-invoice/header/selectors/C_BPartner_ID?isSOTrx=N&isVendor=Y&q=<text>&limit=..` (the
selector the inbox vendor search already uses) now returns, for every item, `taxId` (partner tax id, `""` when
none) and `city` (city of the partner's first active address, `""` when none) next to `id` and `label`:
`{"items":[{"id":"..","label":"Be Soft Drinker, Inc.","taxId":"B12345678","city":"Madrid"}],...}`.
Applies to the business-partner selector asked with `isVendor=Y` (extra keys only; `id`/`label`/paging are
unchanged, so other consumers are not affected). One query for the page's partners and one for their addresses.

## Fixtures

Java and SPA keep independent copies of the totals cases (SPA: `tools/app-shell/__tests__/fixtures/invoice-inbox-totals.json`,
Java: `src-test/resources/com/etendoerp/go/schemaforge/ocr/invoice-inbox-totals-cases.json`). The new cases carry
`"globalDiscount": "<percent>"` at case level and, in `expected`, `discount` (total discount amount), `base`
(AFTER the discount), `linesBase` (before it), `taxes[]` (bases after the discount) and `linesTotal`.
