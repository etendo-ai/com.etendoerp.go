# Configurable attributes (ETP-5977 PoC)

A custom field belongs to the **window** (NEO spec) it was created in, not to the table (decision 2026-12-04, ETP-6587).
`C_Order` backs sales-order, purchase-order and sales-quotation: a field created in Sales Order never shows up in
Purchase Order. A definition stores its window (`ETGO_SF_SPEC_ID`, mandatory) and the `AD_TABLE_ID` of that window's
header entity, which is **derived** from the window by `AttributeDefinitionEventHandler` and never taken from the
request. A value stores `RECORD_ID` and its definition. Supported value types are text (`T`), number (`N`), date (`D`)
and enum (`L`).

## Data model and limitations

| Object | Purpose |
|---|---|
| `ETGO_ATTR_DEF` | Tenant-owned definition with window (spec), derived AD table, type and order. Unique `(client, spec, value)`. |
| `ETGO_ATTR_DEF_OPTION` | Enum choices for a definition. |
| `ETGO_ATTR_RECORD_VALUE` | Typed value identified by `(RECORD_ID, ETGO_ATTR_DEF_ID)`. |

`RECORD_ID` is intentionally polymorphic and has no foreign key to business records. This permits one value table to
serve multiple AD tables, while losing database-enforced referential integrity and delete cascade. Value writes resolve
the definition's table through `ModelProvider`/AD metadata, validate that the record exists, and enforce readable
client/organization scope. Tenant isolation remains enforced on definitions, options, values and grid reads.

**Deleting a record deletes its values; deleting a definition with values is refused** (ETP-6588). `CustomFieldRecordCleanup` observes the DAL entities of the
header tables of every allowed window (resolved from `CustomFieldTargets` and the spec metadata, no entity named) and,
on a record's delete, removes the values of that record, of that record's client, for definitions on that record's
table, in the delete's own transaction: a delete that fails keeps them. It is not behind the flag (integrity, not
behaviour). The observed tables are resolved on first use and cached; an empty result (a fresh install whose specs
are pushed later) or a failed resolution is not cached and never fails the unrelated write: the empty case logs one
warning until tables appear, a failure logs an error and the next event retries. A record deleted without the DAL (raw SQL inside a process) still leaves orphans: an open item of the
`custom-fields` flag (`raw-sql-delete-orphans`). A definition, in turn, is deleted only when it has no values (see the
NEO contract below).

**Mandatory fields (ETP-6693).** A definition marked `mandatory` binds only while it is active, on every channel
(REST single and batch, MCP, any DAL write):

- **A mandatory value cannot be cleared**: `null` for it in a record write, `DELETE .../attributeValue/<id>`, or an
  update setting the value's `active` to false answers 422 `business_rule` (`messageKeys:
  [ETGO_CustomFieldMandatory]`, "{name} is mandatory: it cannot be left empty."), with the definition id in
  `error.field` on the record write and the single-value endpoint (the `attributeValue` pre-hook,
  `CustomFieldValueClearing`). `AttributeValueEventHandler` enforces it on every other write path, without the field.
  It is checked after the tenant guard and the lock rule, so another client's row still answers the neutral 404 and a
  closed record its lock refusal. Deleting the **record** still deletes its values: `CustomFieldRecordCleanup` is a
  bulk HQL delete, which fires no value event.
- **A record write must leave every active mandatory field of the window with a value**, sent in that write or
  already stored (an inactive value row does not count). The first one left empty, in display order, is refused with
  the same key, its id in `error.field`. A field made mandatory after the record got its values counts too. Creating
  the business record is not gated: a record may exist without its custom fields until they are written or it is
  completed. The single-value endpoint checks only the clearing rule above.
- **Completing a record needs its mandatory fields**: 422 `business_rule` (`messageKeys:
  [ETGO_CustomFieldMandatoryMissing]`, "Fill in the mandatory custom fields before completing: {names}."), the first
  missing id in `error.field`. See "Completion guard" below.
- **No retroactive validation**: marking a field mandatory is never refused because records lack it; they are refused
  only when their custom fields are next written or the record is completed. Settings says so next to the toggle.
- **A mandatory list keeps an option**: deactivating or deleting the last active option of an active mandatory list
  field, and marking a list field mandatory (or reactivating it, or turning a mandatory field into a list) while it has
  no active option, answer 422 `business_rule` (`messageKeys: [ETGO_CustomFieldMandatoryListNeedsOption]`). So a new
  mandatory list field is created optional and marked mandatory once its options exist (Settings does it in that
  order). Deleting the definition itself takes its options with it and is not refused for this reason.

#### Completion guard

`CustomFieldsCompletionGuard` implements the generic, CDI-discovered `NeoRecordProcessGuard` (`schemaforge`
package, run by `NeoRecordProcessGuards`, modelled on `NeoListContributor`). Shared code calls the runner at the
three places a record is processed, and names no entity:

| Call site | Runs before | Windows it covers |
|---|---|---|
| `NeoProcessService.executeDbProcedure` (through `DbProcedurePreChecks.refusal`) | the DocAction procedure only — the request names a `docAction`, or the procedure is the one of the table's `DocAction` / `Processing` button column (any other procedure on a draft, e.g. `UpdateLines`, `Calculate_Freight`, `Generatetemplate`, is not checked although its stored DocAction is `CO`) — on the DocAction value that will **actually** run (`DocActionResolution#docActionToRun`: the request's `docAction`, else the stored one, which is what the SPA's Confirm sends `fieldValues.documentAction` for) | the `DOCUMENT` windows completed by `C_Order_Post` / `M_InOut_Post`: sales-quotation, sales-order, return-from-customer, purchase-order, return-to-vendor, goods-shipment, return-material-receipt, goods-receipt, return-to-vendor-shipment |
| `AbstractInvoiceHeaderHandler.refuseCompletionBeforeWrites` (sales and purchase invoice handlers, next to `InvoiceCompletionLineGuard`) | the invoice completion, which replaces `C_Invoice_Post`; checked before the pre-completion writes (total discount, rectification codes), which a pre-hook refusal would not roll back | sales-invoice, purchase-invoice |
| `NeoButtonActionHelper.executeButtonActionCore` | every button process, classic or OBUIAPP | the `PROCESSED` windows, on the button their allowlist entry declares (`CustomFieldTargets#completionButton`): `Processing` for goods-movements, internal-consumption and physical-inventory, `EM_APRM_Process_Payment` (Process Payment) for payment-in and payment-out |

The guard declines unless the flag is on (`NeoRecordProcessGuard#isActive`, read before the runner loads the record), resolves the record's window structurally (the active mandatory
definitions on the tab's table, grouped by window; the record's membership by the window's header-tab where clause),
answers only for `DOCUMENT` windows on DocAction `CO` and `PROCESSED` windows on their declared button, and only while
the record is still editable by its lock rule (a void, a reactivation or a process of a closed record is never
checked). Other buttons of a `PROCESSED` window (generate lines, update quantities, add scheduled payments, remove a
draft payment) are not completions and are not checked. A `NONE` window is never completed.

The SPA shows the refusal as the generic action toast (V1; no DetailView change).

Before reading the values the guard flushes the session, so values written earlier in the same transaction (a batch)
count. A pending write that cannot flush, or any other failure inside the guard, fails the process: the runner
propagates it and the procedure never runs unchecked. The extension point itself (contract, call sites, rules for a
new guard) is documented in `neo-headless.md` §5.3.8.

**Not guarded, on purpose:** documents generated by other documents (`CreateDraftInvoiceHandler`,
`CreatePurchaseInvoiceHandler`, `ReturnInvoiceSupport`, `InvoiceInboxConfirmWork`) and payments registered or
confirmed from an invoice (`PaymentRegistrationService`, `PaymentDraftEditService#confirmDraftPayment`) are processed
by services that call none of the three sites. Recorded as `mandatory-not-enforced-system-generated` on the
`custom-fields` flag. Once such a document or payment is completed, its custom fields lock (`DOCUMENT` /
`PROCESSED`), so a mandatory field left empty there cannot be filled afterwards from the app.

#### Mandatory messages

| Key | English (`neo_hints_en`) | Spanish (`neo_hints_es`) |
|---|---|---|
| `ETGO_CustomFieldMandatory` | `{0} is mandatory: it cannot be left empty.` | `{0} es obligatorio: no puede quedar vacío.` |
| `ETGO_CustomFieldMandatoryMissing` | `Fill in the mandatory custom fields before completing: {0}.` | `Completa los campos personalizados obligatorios antes de completar: {0}.` |
| `ETGO_CustomFieldMandatoryListNeedsOption` | `A mandatory list field needs at least one active option.` | `Un campo de lista obligatorio necesita al menos una opción activa.` |

`{0}` is the field's name for `ETGO_CustomFieldMandatory`, and the names of every missing field, comma-separated, in
display order, for `ETGO_CustomFieldMandatoryMissing`. They are catalog keys only (`NeoMessageText`), in the request
language.

#### Known limitations (mandatory)

- **`error.field` only where NEO raises the refusal itself.** The record write (`POST .../attributeValue` with
  `values`), the single-value pre-hook (`DELETE`, or `active` set to false, on `.../attributeValue/<id>`) and the
  completion guard name the definition in `error.field`. A refusal raised by a DAL event handler on any other path
  (`AttributeValueEventHandler`, `AttributeOptionEventHandler`, `AttributeDefinitionEventHandler`) carries the key and
  its text but no `error.field`; `ETGO_CustomFieldMandatoryListNeedsOption` never names a field.
- **Windows whose header-tab where clause has `@token@` placeholders are skipped by the completion guard.** A
  header-level check cannot resolve them (`CustomFieldTargets#windowFilter` fails closed, so such a window cannot
  receive values either); the guard logs a warning (`Mandatory custom fields not checked on window <spec>`) and lets
  the process run.
- **Generated documents and payments** are not checked (above, `mandatory-not-enforced-system-generated`).

A definition applies to every record of its window. Custom fields V1 dropped the PoC's per-category scoping
(decision 2026-12-03): there is no categorizer configuration and no scope rows.

### Windows that accept custom fields

`CustomFieldTargets` (attributes package) holds the explicit, versioned allowlist: spec name to header entity name.
Only the header (master) entity of a main window is allowed; never a child tab, never an accounting or configuration
table. The 28 windows below were validated on 2026-12-04; accounting documents (amortization, manual journals,
receipt-invoice links), invoice-inbox, remittance and match-rule stay out. Adding a window is a reviewed code change.

| Window (spec) | Header entity | Table |
|---|---|---|
| `contacts` | `businessPartner` | `C_BPartner` |
| `product` | `product` | `M_Product` |
| `business-partner-category` | `businessPartnerCategory` | `C_BP_Group` |
| `product-category` | `productCategory` | `M_Product_Category` |
| `price-list` | `priceList` | `M_PriceList` |
| `warehouse` | `warehouse` | `M_Warehouse` |
| `sales-quotation` | `quotation` | `C_Order` |
| `sales-order` | `header` | `C_Order` |
| `goods-shipment` | `goodsShipment` | `M_InOut` |
| `return-material-receipt` | `returnMaterialReceipt` | `M_InOut` |
| `sales-invoice` | `header` | `C_Invoice` |
| `return-from-customer` | `customerReturn` | `C_Order` |
| `purchase-order` | `header` | `C_Order` |
| `goods-receipt` | `goodsReceipt` | `M_InOut` |
| `return-to-vendor-shipment` | `returnToVendorShipment` | `M_InOut` |
| `purchase-invoice` | `header` | `C_Invoice` |
| `return-to-vendor` | `header` | `C_Order` |
| `goods-movements` | `movement` | `M_Movement` |
| `internal-consumption` | `internalConsumption` | `M_Internal_Consumption` |
| `physical-inventory` | `inventory` | `M_Inventory` |
| `payment-in` | `finPayment` | `FIN_Payment` |
| `payment-out` | `header` | `FIN_Payment` |
| `financial-account` | `account` | `FIN_Financial_Account` |
| `payment-term` | `header` | `C_PaymentTerm` |
| `assets` | `assets` | `A_Asset` |
| `service-project` | `serviceProject` | `C_Project` |
| `asset-group` | `assetCategory` | `A_Asset_Group` |
| `cost-center` | `costCenter` | `C_Costcenter` |

**Which window a record belongs to** is decided structurally, by the HQL where clause of the window's header AD tab
(`e.salesTransaction=true AND ...` on Sales Order, `e.receipt='Y'` on Payment In), never by naming a spec in shared
code. It is applied to value writes (a value for a purchase order on a Sales Order field answers 422
`custom_field_record_outside_window`, `messageKeys: [ETGO_CustomFieldsRecordOutsideWindow]`, from the
`attributeValue` pre-hook; `AttributeValueEventHandler` repeats the check for every write path). On a value write a
header clause with `@token@` placeholders fails closed. The attribute filter/sort list does not apply the clause itself:
it inherits the list's own where clause from core (the tab where as the normal list resolves it, placeholders
included, plus the read predicate), see "NEO contract".

## NEO contract

- `GET /sws/neo/attribute-definition/attributeDefinition?attributeTargets=true` returns one row per allowed, readable
  window: `spec`, `specId`, `entity`, `tableId`, `tableName`, `label` (the window name), `url` and the identifier
  property. A table shared by several windows (`C_Order`) appears once per window. The workbench uses this response to
  choose a target; it does not hardcode Product.
- Create a definition through `POST /sws/neo/attribute-definition/attributeDefinition` with `spec` set to the chosen
  `specId` and `dataType` in `T/N/D/L`. `table` is read-only and derived. A window outside the allowlist is refused
  with 422 `custom_fields_window_not_allowed` (`messageKeys: [ETGO_CustomFieldsWindowNotAllowed]`).
- List a window's definitions with `?attrSpec=<spec name>`; a name outside the allowlist answers 400. The list holds
  **every** definition of the window, active or not, so Settings can show and reactivate a deactivated field; the
  grid (`attrGrid`) and the filter/sort parameters keep only active ones. The retired `?attrTable=` is refused with
  400 `custom_fields_orphan_parameter` (`messageKeys: [ETGO_CustomFieldsRetiredParameter]`) instead of being ignored.
- Every definition read (the list and a read by id) carries `valueCount` on each row (ETP-6588): the number of value
  rows the definition has, counting only rows of its own client. Settings offers only Deactivate for a field with
  values, Delete only when `valueCount` is 0, and locks the type of a field in use.
- **A definition with values cannot be deleted** (ETP-6588): `DELETE .../attributeDefinition/<id>` answers 422
  `business_rule` (`messageKeys: [ETGO_CustomFieldDefinitionInUse]`) and nothing is deleted; deactivate it instead.
  Before ETP-6588 the delete removed the definition's values with it. Enforced by `AttributeDefinitionEventHandler`
  on every write path; a definition of another client still answers the neutral 404.
- Create/update/delete a value through `/sws/neo/attribute-definition/attributeValue` with `recordId` and
  `attributeDefinition` (plus one typed value field). Direct list and get-by-ID reads of this endpoint are disabled:
  value reads are returned only inside the target entity's authorized `attrGrid=true` response, or for one record
  (see "One record's custom fields" below). The workbench uses the
  value IDs from that response for update/delete. Enum options use `enumOption`.
- `dateValue` is a real calendar date, `yyyy-MM-dd`, optionally followed by a `T...` time part that is dropped;
  `numberValue` is a JSON number or a numeric string. Anything else (`2026-13-45`, `2026-02-30`, `abc`) answers 422
  `invalid_value` with `messageKeys: [ETGO_CustomFieldInvalidDate]` or `[ETGO_CustomFieldInvalidNumber]` from the
  `attributeValue` pre-hook. It is refused here because the platform's JSON date parser is lenient and would roll an
  impossible date over (`2026-13-45` to `2027-02-14`).
- **A text or list value holds at most 2000 characters** (ETP-6747): the field length of `textValue`
  (`ETGO_ATTR_RECORD_VALUE.VALUE_TEXT`), read from the model by `ConfigurableAttributeRules.textValueMaxLength()`, so
  widening the column needs no code change. A longer `textValue` answers 422 `invalid_value` with
  `messageKeys: [ETGO_CustomFieldValueTooLong]`, a message that names the field and the limit ("Nota admite como
  máximo 2.000 caracteres.") and `error.field: "textValue"`. It is checked before the DAL, whose own length check
  answered a raw 500 `server_error` naming the column and echoing the value. Characters are counted as the DAL counts
  them (UTF-16 units: an emoji counts as two).
- **Clearing a value means deleting it.** An update that sends the typed field as `""`, blanks or `null` answers 422
  `business_rule` (`messageKeys: [ETGO_CustomFieldValueEmpty]`); send `DELETE .../attributeValue/<id>` instead. A
  value row always holds exactly one typed value.
- Read a generic entity grid with one paginated `GET` to that entity's metadata-provided URL plus `attrGrid=true`.
  Each row gets `_attributes[definitionId]`; the response includes `attributeGrid` definitions (with enum options).
- Filter with an `attrFilters` JSON array and sort with `attrSortDef`/`attrSortDir`. Definitions resolve by the spec
  of the request: a definition of another window is rejected (400).
- **The list's own `criteria` and `_sortBy` combine with them (ETP-6591).** The attribute page starts from core's own
  query for the same DAL params the normal list uses (`NeoListAggregateQuery.sortedOf`): `criteria`, `_sortBy`, the
  header-tab where clause and read predicate (`whereAndFilterClause`), the readable client/organization filters and
  the active filter are all core's. On top of it the attribute part adds only the attribute `exists` clauses (AND)
  and, with `attrSortDef`, a left join on the sort definition's value row (and, for a list, on the value's option).
  The page therefore holds exactly the rows a normal list with the same parameters returns, filtered further by the
  attributes. With an attribute sort the order is `attribute value [asc|desc] nulls last`, then the list's own
  `_sortBy` order, then the id; the count uses the same where (without the sort joins, which never change the number
  of rows: one value per record and definition, one option per definition and key). Every request value is a bind
  parameter (`attr*` names, never core's `alias_N` nor OBQuery's `_dal_*`). The page reads as many rows as `_endRow`
  asks, up to 10000 (the SPA's `MAX_REPORT_ROWS`), above the export default (`importConfig.limit.maxRows`, 5000); the
  ceiling only bounds the id list spliced into the row read. A file export of the list (`export=csv|xlsx`) is this
  same GET streamed to a file (`NeoCsvExportService`), so it honours the attribute filter and sort. The SPA's list
  print (`ReportDrawer`) sends the list's own query since ETP-6745, so it honours the native and the custom-field
  filters, joined with AND (`attrFilters`) or OR (`attrFilter` leaves inside `criteria`); client-side narrowing, such as
  a `rowFilter` subset, does not reach it. It drops `_sortBy`, `attrGrid`, `attrSortDef` and `attrSortDir` and sends its
  own `_sortBy`: a native sort is kept, but a list sorted by a custom field prints in the window's default order. That
  difference is accepted (ETP-6834; debt item `print-ignores-custom-field-sort` of the custom-fields flag,
  `flags-registry.json`).
- The sort value is `numberValue` for a number, `dateValue` for a date and `textValue` for text. A **list**
  sorts by what the grid shows (ETP-6835): the option **label** (`name`, not translated), or the stored key when no
  readable active option has it; options with the same label tie. Its filters still match the key. The order is the
  database collation, as for text. The public API sort uses the same order although its responses carry the option
  code.
- Attribute filter/sort parameters on a read by id answer 400 `custom_fields_with_record_id`
  (`messageKeys: [ETGO_CustomFieldsWithRecordId]`), for a query-string `id` and for the path id
  (`GET /<spec>/<entity>/<id>?attrFilters=…`) alike (ETP-6591; the path id used to answer 200 and ignore them): a read
  by id carries no list read predicate (`NeoReadPredicates.forRestListGet`), so its count could otherwise probe the
  values of records the list hides. Refused at the toggle point (`CustomFieldsFlag.refusalForListParameters`), before
  any query. `attrGrid=true` alone is not a filter and is not refused.
- Each `attrFilters` entry has one of two forms, never both (mixing them answers 400):
  - **Operator form** (the one the SPA uses): `{"definitionId":"<id>","operator":"<op>","value":<v>}`;
    `between` sends `"start"` and `"end"` (inclusive) instead of `value`; `isNull` / `isNotNull` send no value.

    | Type | Operators |
    |---|---|
    | Text (`T`) | `iContains`, `iNotContains`, `iStartsWith`, `iEquals`, `iNotEqual`, `isNull`, `isNotNull` — case-insensitive |
    | Number (`N`) | `equals`, `notEqual`, `greaterThan`, `greaterOrEqual`, `lessThan`, `lessOrEqual`, `between`, `isNull`, `isNotNull` |
    | Date (`D`, `yyyy-MM-dd`) | `equals`, `lessThan`, `greaterThan`, `between`, `isNull`, `isNotNull` |
    | List (`L`) | `equals`, `notEqual`, `isNull`, `isNotNull`; `value` is one option key or an array of 1-100 keys (any of / none of) |

  - **Legacy form**: `min`, `max` (number or date, inclusive), `prefix` (text, case-sensitive) and `equals` (exact).
- **An attribute condition can be ORed with native ones (ETP-6828).** `attrFilters` entries are always ANDed with the
  rest of the filter. To combine one any other way, send it inside `criteria` as the leaf `{"attrFilter": {...}}`, at
  any depth, with the content of an `attrFilters` entry (either form, same validation, refusals and semantics):

  ```json
  {"_constructor": "AdvancedCriteria", "operator": "or", "criteria": [
    {"fieldName": "documentStatus", "operator": "equals", "value": "CO"},
    {"attrFilter": {"definitionId": "<id>", "operator": "iContains", "value": "x"}}]}
  ```

  It applies to the list, its count and export, `_distinct`, `_summary` and the whole-set totals, under the same flag,
  window and read-by-id checks as `attrFilters`. At most 20 such leaves per request (`…TooManyFilters`), besides the 20
  of `attrFilters`. The leaf holds only its `attrFilter` key: next to any other key, or
  inside a clause that is not a group, the request answers 400 `query_parameter_refused`. How it reaches the query: `docs/neo-headless.md`, *List parameters core reads as query
  text*. The app sends it only for an advanced filter joined with OR; the public API has no OR and never sends it.
  Performance: with 100k records and 300k values, the slowest OR request took about 0.7 s over HTTP. No index serves a
  "contains" search; if it becomes slow, a trigram index on `upper(value_text)` is the first option.
- Semantics shared by both forms:
  - Only an **active** value row counts. `isNull` = the record has no active value row for the definition
    (`not exists`); `isNotNull` = it has one.
  - The negations `iNotContains`, `iNotEqual` and `notEqual` (one key or a list) **drop a record that has no value**,
    as core drops a row whose AD column is null for the same operator (`col != x` / `not(col like x)` is never true
    on a null). Combine with `isNull` in another request to see the empty ones.
  - A list value is the option key the value row stores (`ETGO_Attr_Record_Value.textValue`), the `value` of each
    entry of `attributeGrid[].options` — not the option row id. The match is exact.
  - A date compares calendar days in the server's time zone, half-open on the next day, so a stored time still
    belongs to its day: `equals` = the whole day, `lessThan` = strictly before the day, `greaterThan` = strictly after
    it, `between` and legacy `min`/`max` are inclusive days.
  - An operator that does not fit the definition's type, a value that does not parse, `start` after `end`, a value
    sent with `isNull`, or a list of values on a non-list definition answers 400 `custom_fields_invalid_parameter`.
    Every malformed-parameter refusal carries one key in `messageKeys` and its text in the request language
    (catalog `neo_hints_{en,es}.properties`, through `NeoMessageText`; a `{0}` placeholder names the parameter):
    `ETGO_CustomFieldsInvalidDefinitionId`, `…SortDirection`, `…FiltersNotArray`, `…TooManyFilters` (20),
    `…FilterNotObject`, `…MixedFilterForms`, `…OperatorNotForType`, `…OperatorTakesNoValue`, `…BetweenNeedsRange`,
    `…OperatorNeedsValue`, `…ValueListNotForType`, `…ValueListSize` (1-100), `…ValueListEntries`, `…EmptyOperand`,
    `…RangeReversed`, `…PrefixTextOnly`, `…RangeNumberOrDateOnly`, `…EqualsCombined`, `…FilterWithoutOperand`,
    `…NotANumber`, `…NotADate` (all `ETGO_CustomFields…`), plus `ETGO_CustomFieldsDefinitionNotUsable` for a
    definition that is not an active definition of the window and `ETGO_CustomFieldsListReadOnly` for a request that
    is not a list read. They are thrown as `NeoRefusalException` and the list GET (`NeoCrudHandler`) answers the
    refusal as is; a list page that throws a plain `IllegalArgumentException` still answers an unkeyed 400.
- `attrGrid` and the filter/sort parameters are accepted only on the header list of an allowed window; anywhere else
  (another spec, a child tab) the request answers 400 `custom_fields_window_not_allowed`.
- The list's whole-set totals apply the custom-field filter (ETP-6833): the footer `listTotals` (sales quotation,
  sales order, purchase order, sales invoice, purchase invoice) and the sidebar `summary` (payment in, payment out,
  financial account) come from `NeoListAggregateQuery#groupBy`, which ANDs every `NeoListContributor#listNarrowing`
  onto the list's remembered filters, so a total covers exactly the rows the filtered list returns. They travel in
  the same list GET, so the client sends nothing extra.
- `_summary` (the grid summary row) applies the custom-field filter too (ETP-6833; it used to answer 400
  `custom_fields_with_list_criteria`, now removed): when a list contributor narrows the request,
  `NeoReadPredicates#fetchRead` answers it with `NeoListAggregateQuery#summaryResponse` (core's summary functions,
  core's joins and where clause, plus the attribute predicate with its values bound) in the same shape core gives. The
  attribute sort does not apply to a summary. Without a custom-field parameter core answers `_summary` unchanged.
  A blank `_summary=` sent with custom-field parameters is not a summary: it answers 400
  `custom_fields_invalid_parameter` (`messageKeys: [ETGO_CustomFieldsListReadOnly]`).
- `?_distinct=<field>` (the filter dropdown values) applies the custom-field filter (`attrFilters` or the
  single-filter form) as the list does (ETP-6832): `CustomFieldsListContributor#listNarrowing` ANDs the same
  `exists` predicate (`AttributeListQuery#narrowing`, built by `AttributeListHql`, values bound as parameters)
  onto the values query, so a dropdown offers only values present in the filtered list. The attribute sort does not
  apply (the values have their own order). The fetch skips the hook pipeline, so the contributor runs the toggle point
  itself: flag off, a window outside the allowlist, a read by id, an orphan or a malformed parameter answer the same
  refusal as on the list.
- A dependent parameter sent without the one it qualifies is an orphan and answers 400
  `custom_fields_orphan_parameter` (`messageKeys: [ETGO_CustomFieldsOrphanParameter]`): `attrSortDir` without
  `attrSortDef`, `attrFilterMin/Max/Prefix/Eq` without `attrFilterDef`, or `attrFilters` mixed with the single-filter
  form.
- Business-rule refusals of the three event handlers answer 422 `business_rule` with one key in `messageKeys` and
  its catalog text (`neo_hints_{en,es}.properties`), on REST single, batch and any DAL write:

  | Key | Refused write |
  |---|---|
  | `ETGO_CustomFieldUnsupportedType` | `dataType` outside `T/N/D/L` |
  | `ETGO_CustomFieldTypeLocked` | changing the type or window of a definition that has values |
  | `ETGO_CustomFieldsWindowNotAllowed` | a definition on a window outside the allowlist |
  | `ETGO_CustomFieldsRecordOutsideWindow` | a value for a record that is not a row of the definition's window |
  | `ETGO_CustomFieldDefinitionRequired` / `ETGO_CustomFieldDefinitionInactive` | a value without a definition, or on an inactive one |
  | `ETGO_CustomFieldClientMismatch` / `ETGO_CustomFieldOrgNotReadable` | a value outside the definition's client or a readable organization |
  | `ETGO_CustomFieldValueIdentityLocked` | changing `recordId` or `attributeDefinition` of a value |
  | `ETGO_CustomFieldOneValueColumn` / `ETGO_CustomFieldValueEmpty` / `ETGO_CustomFieldValueTypeMismatch` | more than one typed value, none, or the one that does not match the type |
  | `ETGO_CustomFieldEnumValueNotOption` | a list value that is not the key of an active option |
  | `ETGO_CustomFieldOptionNeedsList` / `ETGO_CustomFieldOptionKeyRequired` | an option on a non-list field, or without a key |
  | `ETGO_CustomFieldOptionInUse` | renaming the key of, deactivating or deleting an option a value uses (relabelling `name` is allowed) |
  | `ETGO_CustomFieldRecordNotEditable` / `ETGO_CustomFieldRecordProcessed` | creating, changing or deleting a value of a record its window's lock rule closes (ETP-6588): the first for a document out of draft (`DOCUMENT`), the second for a processed record of a window without draft (`PROCESSED`: payments, inventory, consumption, goods movements) |
  | `ETGO_CustomFieldDefinitionInUse` | deleting a definition that has values; deactivate it instead (ETP-6588) |
  | `ETGO_CustomFieldMandatory` | clearing the value of an active mandatory field: delete, or update setting `active` false (ETP-6693; `error.field` on the single-value endpoint) |
  | `ETGO_CustomFieldMandatoryListNeedsOption` | deactivating or deleting the last active option of a mandatory list field, or making a list field mandatory without an active option (ETP-6693) |
  | `ETGO_CustomFieldMandatoryMissing` | completing a record whose active mandatory fields have no value; the first missing id in `error.field` (ETP-6693, completion guard) |

  A row of another client stays a 404 `Record not found`, never a business rule, so it does not reveal the row.
- **Who configures (ETP-6858).** A write (`POST`/`PUT`/`PATCH`/`DELETE`) to `attributeDefinition` or `enumOption` is
  for the System Administrator (role `0`) or a client admin role (`AD_Role.IS_CLIENT_ADMIN = 'Y'`), the rule of
  `NeoAccessHelper.isAdminOrClientAdmin` and of the SPA's `capabilities.isAdminOrClientAdmin`. Any other role, even one
  granted the "Attribute Definition" window, gets 403 `access_denied` (`ETGO_CustomFieldsAdminOnly`: "Only an
  administrator can create, change or delete custom fields." / "Solo un administrador puede crear, modificar o borrar
  campos personalizados."). Checked by `CustomFieldsAdminGate` in the entities' `@NeoExtension` pre-hooks (after the
  flag: with the flag off the answer is still `feature_disabled`), so REST single, batch and MCP all reach it. In
  `/sws/neo/batch` (sync or async) a refused operation fails the batch and the whole batch rolls back. The gate keys
  on the HTTP method only, so a non-admin `POST` to a selector, callout or defaults sub-endpoint of these entities is
  refused too (intended: only the admin Settings page uses them). Reads and `attributeValue` writes are not gated.
  Every other write path (Classic datasource, `/ws/dal`, any DAL write) gets the same rule from the DAL observers
  (`AttributeDefinitionEventHandler`, `AttributeOptionEventHandler` → `CustomFieldsAdminGate.requireAdmin()`,
  ETP-6865), refused with the same `ETGO_CustomFieldsAdminOnly` text (from `neo_hints_*`, in the session language;
  no `AD_MESSAGE` row). Shape per channel: `/ws/dal` answers HTTP 500 with an `<ob:error>` body (on `POST`/`PUT` the
  text is wrapped in exception class names, as `/ws/dal` does for every observer error; `DELETE` gives the plain
  text); the Classic datasource answers `{"status":-1,"error":{"message":"<text>"}}`. The rule reads the session's
  role, not the administrator mode: code writing in admin mode on behalf of a non-admin user is refused too
  (intended). Order of checks: a row of another client still answers only the neutral `Record not found` (tenant
  check first); for a definition in use a non-admin gets the admin refusal and an admin gets the in-use refusal. The
  NEO pre-hook stays, so NEO callers keep the clean 403 before anything is persisted.
- The `attribute-definition` spec is hidden from MCP (`SHOWINMCP = N`). The public API (ETP-6584) never calls it:
  it reads definitions from the record's own window (`attrValues=true`, below), so access follows the resource.
- **The code (`value`) of a definition** matches `^[A-Za-z0-9_]{1,60}$` on create (422 `business_rule`,
  `ETGO_CustomFieldCodeInvalid`) and **never changes after creation**, with or without values (422 `business_rule`,
  `ETGO_CustomFieldCodeLocked`): the public API keys values by it. Enforced by `AttributeDefinitionEventHandler` on
  every write path. An existing code is never re-validated, only frozen. Settings generates `CF_<SLUG>_<base36>`
  codes, which match.
- Date filters (`D`) also accept `greaterOrEqual` and `lessOrEqual` (inclusive calendar days), which back the public
  API's `gte` / `lte` (ETP-6584).

### One record's custom fields (ETP-6588)

**Frozen (decision 2026-12-09):** this contract, the `attribute-definition` spec and the batch shape below are what
ETP-6584 and Settings (ETP-6589) build on; change them only with a coordinated change on both sides.

Both calls answer the same body, and both resolve the record the way the
grid resolves a page: the window must accept custom fields, the role must have access to the window (read for the
`GET`, read-write for the write), and the record must be a readable row of the session's client, of a readable
organization, active, and inside the window's header-tab where clause. The record id alone is never trusted.

**Read** — `GET /sws/neo/attribute-definition/attributeDefinition?attrSpec=<spec>&attrRecord=<recordId>`

**Write** — `POST /sws/neo/attribute-definition/attributeValue`

```json
{ "attrSpec": "sales-order", "recordId": "<recordId>",
  "values": { "<definitionId>": "text | number | yyyy-MM-dd | option key", "<definitionId>": null } }
```

- Merge semantics: a definition that is not a key of `values` is left alone; `null` deletes its value (refused for an
  active mandatory field, ETP-6693); anything else creates or replaces it. After the merge every active mandatory
  field of the window must have a value, or nothing is written. Every value is checked first, then all of them are written in the request's transaction;
  a refusal raised while writing (the value event handler's) rolls the whole request back. Nothing is half written.
- The keys are definition ids, as in a grid row's `_attributes` (decision 2026-12-09). NEO accepts nothing else: the
  public API (ETP-6584) exposes the readable code (`value`) to integrators and its gateway translates codes to ids
  before calling NEO.
- Types: `T` a non-blank string, `N` a JSON number or numeric string, `D` a real `yyyy-MM-dd` (a `T...` time part is
  dropped), `L` the key of an active option. The rules are those of the single-value endpoint above.
- Atomic with the record: inside `POST /sws/neo/batch` the same body joins the batch transaction, so a record and its
  values are created together (`"recordId": "$ref:<op>"`). The operation resolves to the record id.
- The body with `values` is a record write only on `POST`; `PUT`/`PATCH .../attributeValue/<id>` carrying it answers
  400 `custom_fields_invalid_request`.

**Response** (both): `response.data[0]` is the record.

```json
{ "response": { "status": 0, "data": [ {
    "id": "<recordId>", "spec": "sales-order", "tableId": "259", "editable": true,
    "definitions": [ { "id": "...", "value": "CODE", "name": "...", "dataType": "L", "mandatory": false,
                       "sequenceNumber": 10, "options": [ { "value": "A", "label": "..." } ] } ],
    "_attributes": { "<definitionId>": { "value": "A", "id": "<valueId>", "updated": "..." } } } ] } }
```

`definitions` are the active definitions of the record's window only: a sales order and a purchase order share
`C_Order` but not their fields. `_attributes` holds the active values of those definitions; `{}` when there are none.

### Record and values in one write, and the `attrValues` payload (ETP-6584)

Built for the public API (`/api/v1`, its gateway translates definition codes to ids and back), generic for any
caller of the header entity of an allowed window:

**Read** — `attrValues=true` on a list (also an empty page: `_startRow=0&_endRow=-1`, which reads no row; `_endRow` is inclusive, so `_endRow=0` reads one), on a read by id
(`GET /<spec>/<entity>/<id>`), and on a write (the echoed record):

- `response.customFields = { "spec": "<spec>", "definitions": [...] }` with **every** definition of the window the
  session can read, active or not: `id`, `value` (the code), `name`, `dataType`, `mandatory`, `active`,
  `sequenceNumber`, and `options` (`value`, `label`, active options) for a list.
- On each row `_customFields` (`{"<definitionId>": value}`, active values of active definitions: a number as a JSON
  number, a date as `yyyy-MM-dd`, text and list option keys as strings) and `_customFieldsVersion`.
- `_customFieldsVersion` is an opaque digest of the window's active definition ids and the id and `updated` of each of
  the record's active values (`CustomFieldValuesPayload#version`): it changes when a value is created, changed or
  deleted and when a definition is activated or deactivated, never otherwise. The public API puts it in the ETag.
- On each row `_customFieldsEditable` (ETP-6747): whether the window's lock rule lets the record's values change now
  (`AttributeTargetResolver#isEditable` with `CustomFieldTargets#lock`: always `true` for `NONE`; for `DOCUMENT` /
  `PROCESSED` the record is read through the session and judged on its `DocStatus` / `Processed` columns). It is the
  `editable` of "One record's custom fields" below, per row. The app's record tab (`CustomFieldsTab`) reads it; the
  public API gateway does not expose it (not part of the `/api/v1` contract): the gateway builds a resource's
  attributes only from the fields of its public manifest (`filterOutboundRecord` in `@etendo-ai/api-gateway-core`,
  called by `toJsonApiResource` in `schema_forge/gateway/src/public-api/public-api.controller.ts`), and no manifest
  maps `_customFieldsEditable`; `_customFieldsVersion` reaches the client only inside the ETag. Exact semantics:
  - `DOCUMENT` (the default for a window without an explicit lock): `true` only when `DocStatus` is `DR` and, **if the
    table has a `Processed` column**, it is not `Y`. A table without `Processed` is judged on `DocStatus` alone.
  - `PROCESSED`: `true` only when `Processed` is not `Y`.
  - It fails closed: a column the rule requires and the table lacks (`DocStatus` for `DOCUMENT`, `Processed` for
    `PROCESSED`), or a record the session cannot read, gives `false`.
  - **It reflects only the lock rule, never the role's window access.** A role with read-only access to the window
    still gets `true` on a draft (or on any record of a `NONE` window); its write is refused by the record write
    itself, which needs read-write access. A client must combine the flag with the window's access level to decide
    whether to offer editing (the app's tab does: it is read-only without a locked hint when the window access is
    read-only).
- It never refuses, unlike `attrGrid`: with the flag off, on another entity or window, or on an error response it adds
  nothing (no `customFields` member). Its access is the record's window: the role needs no access to the Settings
  window. That is why the app's record tab reads and writes custom fields this way (ETP-6747): a manual role
  without the Settings window (the `attribute-definition` spec) still fills the values of the windows it opens. It is served by `CustomFieldsListContributor` (`enrichList` / `enrichRead`) and on writes by the contributor
  below. It is not one of the attribute list parameters, so it is never refused on a read by id.

**Write** — a REST `POST` / `PUT` / `PATCH` of that header entity (single, or a create inside `POST /sws/neo/batch`)
may carry next to the record's fields:

```json
{ "name": "...", "updated": "<as read>",
  "_customFields": { "<definitionId>": "text | number | yyyy-MM-dd | option key", "<definitionId>": null },
  "_customFieldsVersion": "<as read>" }
```

- `CustomFieldsWriteContributor` (`NeoWriteContributor`, `neo-headless.md` §5.3.9) removes both members before the
  record write. After the record write succeeds it compares `_customFieldsVersion` with the record's current one
  (a difference answers 409 `stale_record`, the record write's own conflict) and writes `_customFields` with
  `AttributeRecordValues.write`: the merge, types, lock rule and mandatory rules of "One record's custom fields"
  below, with the same refusals and `error.field`. A refusal rolls the record write back too: nothing is half written.
- The version is compared after the record write on purpose: the record write already refused a missing or
  unreadable record with 404 and a stale `updated` with 409, so a stale version never reveals another tenant's record.
- A write without `_customFields` on a window with no active definition skips the version check when its
  `_customFieldsVersion` is the one such a window carries (`CustomFieldValuesPayload#matchesWindowWithoutDefinitions`):
  there is no value it could overwrite, so it runs in core's own transaction, exactly like a write without custom
  fields. The public API sends the version on every write of a window that opts in, so this keeps those writes on
  the plain path. A version read while a definition was active still answers 409, and a write with values, or on
  a window with an active definition, always runs the check in one transaction with the record.
- A write that changes only custom fields sends `updated` and `_customFields`; the record's `updated` does **not**
  change (no column changed), only `_customFieldsVersion` does.
- Refused before anything is written: the flag off (403 `feature_disabled`), another entity or a window outside the
  allowlist (422 `custom_fields_window_not_allowed`), `_customFields` that is not an object (400
  `custom_fields_invalid_request`). The members are never dropped in silence.
- A `POST` without `_customFields` is not gated by mandatory fields (a record may exist without them, as in the app);
  a `POST` with them runs the mandatory check of the record write.
- Not on MCP `etendo_create` / `etendo_update`; MCP `etendo_batch` creates do accept them, since they run through
  `BatchService.createRecord` (declared divergence, `neo-headless.md` §4.12.9).

**When a record's custom fields lock** is declared per window, next to the window itself in the allowlist
(`CustomFieldTargets`, `CustomFieldLock`), not inferred from whatever columns the table has (decision 2026-12-10):
assets and service projects carry a `Processed` flag that is no lifecycle the user sees as closed, so a column-based
guess locked them. The evaluation is generic (`AttributeTargetResolver#isEditable` reads the columns the rule names,
never an entity); a column the rule requires and the table lacks fails closed.

| Rule | Editable while | Windows |
|---|---|---|
| `DOCUMENT` | `DocStatus = 'DR'` (the SPA's `isEditableStatus`, `tools/app-shell/src/lib/docStatus.js`) and, when the table has it, `Processed <> 'Y'` | sales-quotation, sales-order, goods-shipment, return-material-receipt, sales-invoice, return-from-customer, purchase-order, goods-receipt, return-to-vendor-shipment, purchase-invoice, return-to-vendor |
| `PROCESSED` | `Processed <> 'Y'` (the table has no `DocStatus`) | goods-movements, internal-consumption, physical-inventory, payment-in, payment-out |
| `NONE` | always | contacts, product, business-partner-category, product-category, price-list, warehouse, financial-account, payment-term, assets, service-project, asset-group, cost-center |

Payments keep their lifecycle in `Status`; `Processed` is `N` only while it is `RPAP` (awaiting payment), so it is the
lock. Internal consumptions keep `Status` (`DR`/`CO`) in step with `Processed`. A new window in the allowlist must
declare its rule; a spec without one gets `DOCUMENT`, the strictest (fail closed). `editable` in the response is that answer. The value event handler enforces the same rule on create,
update and delete of a value through every path, the single-value endpoint and batch included.

| Case | Answer |
|---|---|
| flag off | 403 `feature_disabled` |
| `attrRecord` without `attrSpec` (read) | 400 `custom_fields_orphan_parameter` |
| malformed write: no `attrSpec`, no `recordId`, `values` not an object, or not `POST` | 400 `custom_fields_invalid_request` (`ETGO_CustomFieldsInvalidRecordRequest`) |
| window outside the allowlist | 400 (read) / 422 (write) `custom_fields_window_not_allowed` |
| no access to the window (write needs read-write) | 403 `forbidden` |
| missing record, another client's, an unreadable organization or an inactive record | 404 `Record not found`, identical in every case |
| a readable record of the table outside the window (a purchase order for Sales Order) | 422 `custom_field_record_outside_window` |
| record locked by its window's rule (also on the single-value create, update and delete) | 422 `business_rule` (`ETGO_CustomFieldRecordNotEditable`, or `ETGO_CustomFieldRecordProcessed` for a `PROCESSED` window) |
| a key that is not a definition of the window (or another client's) | 422 `custom_field_unknown` (`ETGO_CustomFieldUnknown`) |
| an inactive definition | 422 `business_rule` (`ETGO_CustomFieldDefinitionInactive`) |
| malformed number or date | 422 `invalid_value` (`ETGO_CustomFieldInvalidNumber` / `ETGO_CustomFieldInvalidDate`) |
| a text or list value longer than the text column, 2000 characters (ETP-6747) | 422 `invalid_value` (`ETGO_CustomFieldValueTooLong`, the message names the field and the limit) |
| blank text, a non-string for `T`/`L` | 422 `business_rule` (`ETGO_CustomFieldValueEmpty` / `ETGO_CustomFieldValueTypeMismatch`) |
| a list key that is not an active option | 422 `business_rule` (`ETGO_CustomFieldEnumValueNotOption`) |
| `null` for an active mandatory field, or a write that leaves one without a value (ETP-6693) | 422 `business_rule` (`ETGO_CustomFieldMandatory`) |

A refusal tied to one key of `values` names it in `error.field`.

**A record created earlier in the same transaction** (a batch that creates the record, then its values) is found:
the session runs with `FlushMode.COMMIT`, so both lookups (the record write and the single-value pre-hook's
`refusalIfRecordOutsideWindow`) flush pending writes first. Before ETP-6588 the single-value path refused such a value
with `custom_field_record_outside_window`.
That flush writes the earlier operations of the batch, so a constraint error of operation n-1 can surface on the
custom-field operation n. The rollback is still the whole batch; only the operation the error is reported on moves.

## Implementation and proof

`AttributeTargetResolver` is the only business-record resolver. It accepts only AD tables mapped to DAL entities with
`id`, `client` and `organization` properties; HQL entity names are obtained from `ModelProvider`, never from request
text. Shared NEO code reaches the feature only through the generic, CDI-discovered `NeoListContributor` hook:
`CustomFieldsListContributor` answers the list page when attribute filter/sort parameters are present (an entity's own
`NeoHandler#listPage` wins), narrows a `_distinct` value fetch (ETP-6832), a `_summary` fetch and the whole-set
list aggregates (ETP-6833) by the same attribute filter (`NeoListContributor#listNarrowing`) and enriches the list response only for an explicit `attrGrid=true`
request. Only the
REST list `GET` reaches it: the batch endpoint carries writes and deletes, never a list, so there is no batch path to
diverge. The completion check reaches shared code the same way, through the CDI-discovered `NeoRecordProcessGuard`
(`CustomFieldsCompletionGuard`, see "Completion guard").

Product remains the original regression fixture. The integration suite also exercises a `BusinessPartner` definition,
generic value create/read/update/delete, and the same attribute filter/sort HQL fragments against the `BusinessPartner`
DAL entity.
This is code-level integration evidence; authenticated browser/API verification of the second target remains pending.

## Schema regeneration and migration impact

The generic model uses `ETGO_ATTR_RECORD_VALUE` and `RECORD_ID`, with no foreign key to a business record. The PoC was
never deployed to any environment, so there is no data to migrate: the normal `update.database` creates the model.
