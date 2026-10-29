# Configurable product attributes (ETP-5977 POC)

Each client defines extra attributes for Product and reads/writes them through NEO. Applicability metadata uses an optional
per-table categorizer; Product is the first case and uses `M_Product.productCategory`.
Evidence, measurements and the decisions still open live in `schema_forge/docs/plans/etp-5977-configurable-attributes-poc-evidence.md`.

## Objects

| Object | Role |
|---|---|
| `ETGO_ATTR_DEF` | One attribute definition per client and target entity (`AD_TABLE_ID`, code, label, type `T`/`N`/`D`/`L`, mandatory flag, explicit `ISGLOBAL`, order). |
| `ETGO_ATTR_DEF_OPTION` | Ordered key/label choices for enum (`L`) definitions. Option keys are unique per definition and are stored as the selected `VALUE_TEXT`. |
| `ETGO_ATTR_TABLE_CONFIG` | Optional single categorizer `AD_Column` per `AD_Table`. Product is seeded with `AD_Column_ID=2012`; only TableDir (19) and unambiguous single-table Search (30) references are accepted. |
| `ETGO_ATTR_DEF_CATEGORY` | Scope rows contain generic `VALUE_ID` values. `ISGLOBAL=Y` with zero rows means global; `ISGLOBAL=N` remains scoped even with zero rows. One or more rows limits a definition to those categorizer values. The nullable `M_PRODUCT_CATEGORY_ID` plus FK is retained as a legacy compatibility column during migration. |
| `ETGO_PRODUCT_ATTR_VAL` | One typed value per (product, definition): `VALUE_TEXT`, `VALUE_NUMBER`, `VALUE_DATE`, `VALUE_BPARTNER_ID` (at most one set). Enum keys use `VALUE_TEXT`. Real FK to `M_PRODUCT` with `ON DELETE CASCADE`. |
| NEO | `product/productAttributeValue` (child of Product) and the `attribute-definition` spec (`attributeDefinition`, `categoryScope`, `enumOption`). |

## Code map

| Class | Responsibility |
|---|---|
| `com.etendoerp.go.attributes.ProductAttributeRules` | Pure value and definition rules. |
| `AttributeCategorizer` | Resolves table/column/reference metadata and tenant-safe categorizer values. |
| `ProductAttributeValueEventHandler`, `AttributeDefinitionEventHandler` | Persistence rules (type, generic scope value, client, lifecycle). |
| `AttributeTenantWriteGuard` | Refuses an update or delete of a record outside the session's readable clients. |
| `ProductAttributeListRequest` / `ProductAttributeListHql` / `ProductAttributeListQuery` | Filter and sort of the Product list by an attribute: parse and validate (pure), build the HQL (pure), run it (DAL). |
| `schemaforge.handlers.AttributeDefinitionReadHandler` | `attrValue=<id>` on the definitions list: global definitions and definitions scoped to that categorizer value. |
| `schemaforge.NeoHandler#listPage`, `NeoListPage` | Generic extension point (no entity named): a customization takes over ordering and paging of a REST list that core cannot express. Product implements it in `ProductDefaultsHandler`. |

Product list filters are sent as the URL-encoded JSON array `attrFilters`, for example
`[{"definitionId":"<id>","min":"1","max":"5"},{"definitionId":"<id>","prefix":"XL"}]`.
Every item names one active Product definition and supplies number/date `min`/`max`, text `prefix`, or enum `equals`.
All items are combined with AND; at most 20 are accepted. Values are validated and bound, never interpolated into HQL.
The former scalar `attrFilterDef` plus `attrFilterMin`/`attrFilterMax`, `attrFilterPrefix` or `attrFilterEq` remains
accepted as a single-filter compatibility form. Sorting remains `attrSortDef` with `attrSortDir`. Exact totals need
`_noCount=false`; otherwise the total is inferred like core does.

Date definitions (`D`) store calendar dates in the typed `VALUE_DATE` column. Enum definitions (`L`) persist their
choices through `POST /sws/neo/attribute-definition/enumOption` with `attributeDefinition`, `value`, `name` and optional
`sequenceNumber`; the key is stored in `VALUE_TEXT`. The option's client must match its definition. Used option keys
cannot be renamed or removed while a Product uses them. Audit timestamps and user fields are server-managed from the
authenticated DAL context and are not part of the POST payload.

The development workbench can load its entire grid in one request by adding `attrGrid=true` to the paginated
`GET /sws/neo/product/product` request. The standard `response.data` Product rows, count, filter and sort remain unchanged;
the response additionally contains `response.attributeGrid.categorizer` and active Product `definitions`. The categorizer
includes `columnId`, `columnName`, `label`, `referenceId`, `targetTableId`, `targetTableName`, `propertyName`, and
`options:[{id,name}]`. Options are active target-table values limited to the current client and readable organizations.
At most 500 options are returned; `optionsTruncated=true` signals that the list is incomplete. High-cardinality
categorizers need a searchable/paginated lookup before broader rollout; this POC assumes a low-cardinality Product category.
Each Product row includes `_categorizer:{valueId,valueName}` when a categorizer is configured. Each saved attribute value
for the current Product page is embedded at `response.data[n]._attributes[definitionId]` as
`{ "value": <text-number-date-or-enum-key>, "id": <value-record-id>, "updated": <token> }`. Enum definitions also include
`options:[{value,label}]` in the grid metadata. A missing definition key in `_attributes`
means the Product has no value for that definition. There is no second value collection to join client-side. Definitions
include `global`, `scopeValueIds` and matching `scopeNames`. The backend reports `global=true` only when the persisted
flag is true and no scope rows exist, so removing the last scope cannot make an attribute global accidentally.

The scope CRUD path remains `categoryScope`, with scalar `valueId` instead of `productCategory` for new writes. Definition
CRUD accepts `global`; set it false when creating a scoped definition, then create its selected scope rows. To switch a
scoped definition to global, delete its scopes and then PUT `global=true`. Deleting the last scope keeps the definition
scoped until that explicit update. IDs may be
Etendo numeric or UUID values, so the API accepts safe alphanumeric IDs up to the configured ID width; the target entity,
client and organization are resolved from AD metadata on the server. If no categorizer is configured for a table, only
global definitions are valid. Values outside a definition's scope are omitted from the grid and refused on writes.

**Legacy migration state:** the checked-in model keeps `M_PRODUCT_CATEGORY_ID` nullable with its FK and adds nullable
`VALUE_ID`; no existing scope rows are dropped or backfilled by this change. The new `ISGLOBAL` defaults to Y on old
definitions, so readers treat any extant scope rows as scoped regardless of that legacy default, and scope/definition
writes normalize such definitions to N. A separate idempotent migration must set `ISGLOBAL=N` for definitions with scope
rows. Reads temporarily fall back to the legacy Product Category ID when `VALUE_ID` is null. Before removing that
compatibility column/FK, a separate idempotent migration must backfill `VALUE_ID` for every old row, compare the old/new
`(definition,value)` pair sets, check tenant ownership and duplicates, then remove the old FK/column only after verification. This POC does not run that migration and is not yet at
the final migrated schema. Deleting a definition removes its value rows in the same DAL transaction before deleting the
definition; readable-client ownership is checked and cross-client child rows fail closed.
This is an opt-in payload; ordinary Product list responses do not load or return this metadata. Writes continue through the
normal `attributeDefinition`, `categoryScope`, `enumOption` and `productAttributeValue` CRUD endpoints.

## Known coupling and limits (accepted for the POC)

1. **The tenant guard lists its entities.** `AttributeTenantWriteGuard` observes the four attribute entities by name. A new
   attribute entity must be added to it. The underlying gap is generic, not specific to attributes: NEO's default
   `DELETE` by id, and a `PUT` that carries the record's `updated` token, do not check the record's client (core's
   `DefaultJsonDataService` loads by id without a readable-client filter). The guard is a stopgap per entity until NEO is fixed.
2. **The value side is written for Product.** `ProductAttributeValueEventHandler` and `ProductAttributeListQuery` assume Product
   and the generated collection `eTGOProductAttrValList`. A second entity needs its own value table, handler and list query, or
   these have to be parameterised by entity. `ETGO_ATTR_DEF` is already shared (`AD_TABLE_ID`).
3. **The module edits Product's NEO configuration.** The "Attribute Values" tab is added from this module to the core Product
   window (140) and `productAttributeValue` is added to the existing `product` spec, the same pattern as
   `productCharacteristic`. This module therefore depends on that window and spec, and `update.database` here changes what
   they expose.

## Traps found while building it

- A DAL parent exposes its child collection only if the child column has `IS_PARENT=Y` **and** `IS_CHILD_PROPERTY_IN_PARENT=Y`.
- A reference column named other than `<Table>_ID` cannot be table-direct (reference 19); use Search (30) with the reference
  value (e.g. `VALUE_BPARTNER_ID`: 30 + 800057).
- `@NeoExtension` handlers are not run for a REST CRUD request when the Spec entity has no `Java_Qualifier`
  (`NeoCrudHandler.dispatchCrudRequestInternal`); `readPredicates` and `listPage` are resolved through the annotation without one.
- Do not leave a `jsonb` column in the schema: `export.database` fails on it.
- A tab with no fields in grid view fails `export.database` validation.
- Renaming or deleting a class leaves its `.class` in `build/classes` and the deployed webapp; a stale `@NeoExtension` class can
  win the `(spec, entity)` claim. Delete it from both when working locally.
