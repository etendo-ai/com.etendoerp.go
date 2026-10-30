# Configurable attributes (ETP-5977 PoC)

The attribute model is table-scoped, not Product-scoped. A definition stores its target `AD_TABLE_ID`; a value stores
`RECORD_ID` and its definition. Supported value types are text (`T`), number (`N`), date (`D`) and enum (`L`).

## Data model and limitations

| Object | Purpose |
|---|---|
| `ETGO_ATTR_DEF` | Tenant-owned definition with AD table, type, global flag and order. |
| `ETGO_ATTR_DEF_OPTION` | Enum choices for a definition. |
| `ETGO_ATTR_TABLE_CONFIG` | Optional AD column used as the target table's categorizer. |
| `ETGO_ATTR_DEF_CATEGORY` | Scope values for a definition. A definition without scope rows is global only when `ISGLOBAL=Y`. |
| `ETGO_ATTR_RECORD_VALUE` | Typed value identified by `(RECORD_ID, ETGO_ATTR_DEF_ID)`. |

`RECORD_ID` is intentionally polymorphic and has no foreign key to business records. This permits one value table to
serve multiple AD tables, while losing database-enforced referential integrity and delete cascade. Value writes resolve
the definition's table through `ModelProvider`/AD metadata, validate that the record exists, and enforce readable
client/organization scope. Direct SQL deletion of a business record can leave an orphan; lifecycle cleanup is a known
follow-up before production use. Tenant isolation remains enforced on definitions, scopes, options, values and grid reads.

The categorical metadata remains dictionary-configured per AD table. Definitions themselves do not carry a category;
scope rows reference generic categorizer IDs, so a table with no configured categorizer supports global definitions only.

## NEO contract

- `GET /sws/neo/attribute-definition/attributeDefinition?attributeTargets=true` returns configured, readable target
  tables from active NEO metadata, with `tableId`, `tableName`, label, spec/entity URL, identifier property and optional
  categorizer. The workbench uses this response to choose a target; it does not hardcode Product.
- Create a definition through `POST /sws/neo/attribute-definition/attributeDefinition` with `table` set to the chosen
  AD table ID and `dataType` in `T/N/D/L`.
- Create/update/delete a value through `/sws/neo/attribute-definition/attributeValue` with `recordId` and
  `attributeDefinition` (plus one typed value field). Direct list and get-by-ID reads of this endpoint are disabled:
  value reads are returned only inside the target entity's authorized `attrGrid=true` response. The workbench uses the
  value IDs from that response for update/delete. Enum options use `enumOption`; table scope rows use `categoryScope`
  with `valueId`.
- Read a generic entity grid with one paginated `GET` to that entity's metadata-provided URL plus `attrGrid=true`.
  Each row gets `_attributes[definitionId]`; the response includes `attributeGrid` definitions and categorizer metadata.
- Filter with an `attrFilters` JSON array and sort with `attrSortDef`/`attrSortDir`. The shared list dispatcher resolves
  the target entity from the request's AD tab and builds parameterized HQL using its DAL entity name.

## Implementation and proof

`AttributeTargetResolver` is the only business-record resolver. It accepts only AD tables mapped to DAL entities with
`id`, `client` and `organization` properties; HQL entity names are obtained from `ModelProvider`, never from request
text. The shared REST list path activates for attribute filter/sort parameters, and grid enrichment activates only for
an explicit list `attrGrid=true` request.

Product remains the original regression fixture. The integration suite also exercises a `BusinessPartner` definition,
generic value create/read/update/delete, and the same attribute filter/sort HQL against the `BusinessPartner` DAL entity.
This is code-level integration evidence; authenticated browser/API verification of the second target remains pending.

## Schema regeneration and migration impact

The generic model uses `ETGO_ATTR_RECORD_VALUE` and `RECORD_ID`, with no foreign key to a business record. Existing
installations must run the checked-in PostgreSQL migration before `update.database` or `export.database`; it renames the
existing table, primary key, and retained constraints/indexes to match the generic model, maps `M_PRODUCT_ID` to
`RECORD_ID`, maps `M_PRODUCT_CATEGORY_ID` to `VALUE_ID`, and removes the business-record/category foreign keys. It
aborts on table collisions, conflicting partially migrated
columns, null target IDs, or duplicate record/definition pairs. The transaction rolls back on any such condition. It
also changes `ISGLOBAL` to `N` for definitions that have explicit scope rows, and preserves the existing
`ETGO_ATTR_DEF_CAT_VALUE_UQ`. It stops if legacy `VALUE_BPARTNER_ID` reference values exist; export or resolve those
rows before retrying because this PoC supports only T/N/D/L.

Before upgrading, take a database backup. Run
[`ETP-5977-generic-attributes-postgres.sql`](migrations/ETP-5977-generic-attributes-postgres.sql) against the Etendo
database while the application is stopped, then run the normal `update.database` and `export.database` tasks. Do not
run the schema update first: it expects the generic names and will not perform the data mapping. The migration removes
the legacy `VALUE_BPARTNER_ID` column only after confirming it contains no values. Runtime instances need their normal
build/deploy cycle to load the renamed entity; this change does not
restart Tomcat.
