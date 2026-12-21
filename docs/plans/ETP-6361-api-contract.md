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

The configuration row comes from the module's reference data (dataset "Invoice Inbox Discarded Documents Purge",
`defaultValues="true"`). It is created when the module is installed or upgraded (Etendo applies a module's reference
data only on install/upgrade, not on a plain `update.database` of a source module) and it never overwrites an
administrator's change to the days. To stop the purge, deactivate the row; if the row is deleted it comes back on the
next install/upgrade of the module.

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

## 7. Matching bands and new-vendor address (follow-up)

Contract of the document (`CURRENT_DATA`) after the matching follow-up. Full rules: `neo-headless.md`
(*Matching*, `newVendor`).

### 7.1 Vendor

Tax id and unique exact name keep linking as before (`matchedBy` `taxId` / `name`). Otherwise the best
whole-name similarity `s` (0-100) decides, over active vendors of the tenant, never over a partner whose
tax id contradicts the printed one:

| `s` | Result |
|-----|--------|
| `< 70` | `new` (name printed) or `none`; no candidates |
| `>= 70` | `linked`, `matchedBy: similarity`, `similarity: s`, up to 3 `candidates` with numeric `similarity`, `candidates[0].probable = true` |

The backend never encodes a collapse: the SPA shows the list EXPANDED for `70 <= s <= 80` (80 included) and COLLAPSED above 80. `vendor.similarity` is dropped when
the user picks a vendor (`selectVendor`) or creates one (`newVendor`).

```json
{ "state": "linked", "matchedBy": "similarity", "id": "V1", "name": "Acme Logistica", "similarity": 85.71,
  "candidates": [{ "id": "V1", "name": "Acme Logistica", "taxId": "A28000727", "similarity": 85.71, "probable": true },
                 { "id": "V2", "name": "Acme Logistics", "taxId": "", "similarity": 70, "probable": false }] }
```

### 7.2 Product (per line)

Whole-string similarity `t` of the best candidate (10 requested, re-ranked, 3 kept, under 50 dropped):

| Result | Shape |
|--------|-------|
| unique exact name | `linked`, `matchedBy: exact` |
| `t >= 70` | `linked`, `matchedBy: suggested`, `similarity: t`, candidates with numeric `similarity` |
| `50 <= t < 70` | `ambiguous`, `id: null`, `similarity: t`, candidates listed, nothing preselected |
| none `>= 50` | `new` |

An `ambiguous` product keeps the document in `ERROR` / `MISSING_FIELDS` (`line[i].product`), so confirm is
refused until the reviewer decides.

```json
{ "state": "ambiguous", "id": null, "similarity": 63,
  "candidates": [{ "id": "P1", "name": "Servicios web", "similarity": 63 },
                 { "id": "P2", "name": "Servicio webs pro", "similarity": 55 }] }
```

### 7.3 `newVendor` address keys

`fields.buildingNumber` (max 16) and `fields.buildingName` (max 35) only with `structured-address-for-sepa`
ON (OFF: ignored, not stored). `fields.region` is a `c_region` id (`""` / `null` clears), valid with or
without the flag. Errors: 422 `invalid_value` (too long), 422 `unknown_region`, 422
`region_country_mismatch` (`error.field = region`). They are stored in `vendor.extracted` together with
`regionName` and echoed in the document read. On confirm, with the flag ON and an explicit `buildingNumber`,
the contact address uses it instead of splitting the address line (a `buildingName` alone still splits the
line into street and number and is sent as typed); `region` is always seeded when it is
still valid for the country (a stale one is left out). The country is the typed `countryName` (else the
read `country`). `countryName` accepts, exactly: the ISO code, the (translated) name or label as before, or the explicit
marker `id:<c_country_id>` with the exact id of an ACTIVE country (what the SPA stores for a country whose
label maps to no ISO code, locale independent; e.g. `id:105`). The marker is case-sensitive, trimmed as a
whole, with nothing between `id:` and the id. A BARE id (`106`, `100`, a postal fragment) is NOT a country:
the core ids are numeric and an OCR-read number must never become one. No prefix or fuzzy matching: an
unknown id or any other text resolves to no country (the address is then missing `countryName`, and a region
of that country is `region_country_mismatch`).

Length caps (the `C_Location` columns, with and without the flag): `fields.address` max 60, `fields.city`
max 60, `fields.postalCode` max 10; longer is 422 `invalid_value` (`error.field` = the key), like
`buildingNumber` / `buildingName`.

**Address validation (live, `validation.missing`).** With `structured-address-for-sepa` ON, a new vendor
needs street (`address`), `city` and country together, exactly what confirm enforces (blank country = Spain;
building number/name optional). With the flag OFF nothing changes at API level: any of address, postal
code, city or country is enough, a gap is the bare `vendorAddress` code with no detail, and confirm answers
`vendor_address_missing`. A structured gap keeps the code `vendorAddress` in `validation.missing` and adds a
detail:

```json
{ "valid": false, "missing": ["vendorAddress"],
  "missingDetail": { "vendorAddress": { "structured": true, "require": "all",
                                         "fields": ["address", "city"] } } }
```

`fields` use the keys of `vendor.extracted` (`address`, `city`, `countryName`); `require` is always `all`
(every field listed must be filled). A printed country that matches no country is `countryName`.
`missingDetail` is absent when no code carries a detail (flag OFF, or a linked vendor with a missing address).
The same `missingDetail` is in the `not_valid` refusal body, and `mark-reviewed` is gated by the same
address rule server-side (422 `not_valid`, `vendorAddress` in `missing`). Confirm refused for the structured
gap: 422 `vendor_address_incomplete` (`error.fields`, `error.require`, message key
`ETGO_InvoiceInboxVendorAddressIncomplete`); `vendor_address_missing` stays for a linked vendor and for flag
OFF. If creating the address still fails with the flag ON, the row gets `ERROR_DETAIL`
`{"code":"vendor_address_incomplete","params":{"fields":[..],"require":"all"}}` (`confirm_failed` envelope:
`error.detailCode` / `error.detailParams`) instead of `step_failed` with the raw
`Missing required field(s): streetName` text.

**Listed status (flag ON).** The stored `validation` of a row is frozen at processing time and computed with
the uploader's account: with the flag ON, a new vendor whose OCR printed only postal code + city ends as
`ERROR` / `MISSING_FIELDS` in the list. The review GET recomputes the verdict live in the reader's request.

Resending an untouched stored value (e.g. an OCR address longer than its cap) in `newVendor.fields` is a
no-op; only a NEW value over the cap is refused.

### 7.4 Known limitations (follow-up)

- The vendor similarity query scans every active vendor of the tenant and normalizes each name on the fly (no functional `pg_trgm` index): fine for thousands of vendors, to be revisited for very large catalogs (W7).
- Without the `pg_trgm` extension the similarity search is skipped (empty answer) and vendors fall to `new` / `none`.
- (S2) The Java and SQL normalizers can diverge on databases with C/POSIX collation for non-ASCII letters outside the fold map (e.g. `ł`, `ø`, `ß`), lowering the score; a DB test comparing `VendorNameNormalizer.sqlExpression` with `normalize()` would pin the pair.
- (S5) When two vendors normalize to the same name (e.g. "ACME SA" vs "ACME SL" after suffix stripping) the tie-break pre-selects one at 100 % and the SPA shows it collapsed; consider expanding the list when the top two similarities are equal.
- (S6) The SPA's `extractedCountry` uses `countryName ?? country` while the backend skips a blank `countryName`; they diverge only if `countryName` is stored as `""` (the picker never sends that today).
