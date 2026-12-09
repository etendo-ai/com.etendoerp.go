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
client/organization scope. Direct SQL deletion of a business record can leave an orphan; lifecycle cleanup is a known
follow-up before production use. Tenant isolation remains enforced on definitions, options, values and grid reads.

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
`attributeValue` pre-hook; `AttributeValueEventHandler` repeats the check for every write path) and to the attribute
filter/sort list query. A header clause with `@token@` placeholders fails closed.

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
- Create/update/delete a value through `/sws/neo/attribute-definition/attributeValue` with `recordId` and
  `attributeDefinition` (plus one typed value field). Direct list and get-by-ID reads of this endpoint are disabled:
  value reads are returned only inside the target entity's authorized `attrGrid=true` response. The workbench uses the
  value IDs from that response for update/delete. Enum options use `enumOption`.
- `dateValue` is a real calendar date, `yyyy-MM-dd`, optionally followed by a `T...` time part that is dropped;
  `numberValue` is a JSON number or a numeric string. Anything else (`2026-13-45`, `2026-02-30`, `abc`) answers 422
  `invalid_value` with `messageKeys: [ETGO_CustomFieldInvalidDate]` or `[ETGO_CustomFieldInvalidNumber]` from the
  `attributeValue` pre-hook. It is refused here because the platform's JSON date parser is lenient and would roll an
  impossible date over (`2026-13-45` to `2027-02-14`).
- **Clearing a value means deleting it.** An update that sends the typed field as `""`, blanks or `null` answers 422
  `business_rule` (`messageKeys: [ETGO_CustomFieldValueEmpty]`); send `DELETE .../attributeValue/<id>` instead. A
  value row always holds exactly one typed value.
- Read a generic entity grid with one paginated `GET` to that entity's metadata-provided URL plus `attrGrid=true`.
  Each row gets `_attributes[definitionId]`; the response includes `attributeGrid` definitions (with enum options).
- Filter with an `attrFilters` JSON array and sort with `attrSortDef`/`attrSortDir`. A date filter compares calendar
  days in the server's time zone: `equals` matches the whole day, `min`/`max` are inclusive days. Definitions resolve by the spec
  of the request: a definition of another window is rejected (400). The list query adds the window's header-tab where
  clause, so the page and its count hold only that window's rows.
- `attrGrid` and the filter/sort parameters are accepted only on the header list of an allowed window; anywhere else
  (another spec, a child tab) the request answers 400 `custom_fields_window_not_allowed`.
- The list's own criteria do not combine with the custom-field filter/sort yet: `attrFilters`, `attrFilterDef` or
  `attrSortDef` together with the list's `criteria` or `_sortBy` answer 400
  `custom_fields_with_list_criteria` (`messageKeys: [ETGO_CustomFieldsWithListCriteria]`) instead of silently dropping
  one side. `_summary` with any custom-field parameter is refused the same way. ETP-6591 makes them combine.
- `?_distinct=<field>` (the filter dropdown values) is served before the custom-field parameters are read, so it
  ignores them: its values are never narrowed by a custom-field filter.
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

  A row of another client stays a 404 `Record not found`, never a business rule, so it does not reveal the row.
- The `attribute-definition` spec is hidden from MCP (`SHOWINMCP = N`). MCP/API exposure comes with ETP-6584.

## Implementation and proof

`AttributeTargetResolver` is the only business-record resolver. It accepts only AD tables mapped to DAL entities with
`id`, `client` and `organization` properties; HQL entity names are obtained from `ModelProvider`, never from request
text. Shared NEO code reaches the feature only through the generic, CDI-discovered `NeoListContributor` hook:
`CustomFieldsListContributor` answers the list page when attribute filter/sort parameters are present (an entity's own
`NeoHandler#listPage` wins) and enriches the list response only for an explicit `attrGrid=true` request. Only the
REST list `GET` reaches it: the batch endpoint carries writes and deletes, never a list, so there is no batch path to
diverge.

Product remains the original regression fixture. The integration suite also exercises a `BusinessPartner` definition,
generic value create/read/update/delete, and the same attribute filter/sort HQL against the `BusinessPartner` DAL entity.
This is code-level integration evidence; authenticated browser/API verification of the second target remains pending.

## Schema regeneration and migration impact

The generic model uses `ETGO_ATTR_RECORD_VALUE` and `RECORD_ID`, with no foreign key to a business record. The PoC was
never deployed to any environment, so there is no data to migrate: the normal `update.database` creates the model.
