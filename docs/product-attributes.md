# Configurable attributes (ETP-5977 PoC)

The attribute model is table-scoped, not Product-scoped. A definition stores its target `AD_TABLE_ID`; a value stores
`RECORD_ID` and its definition. Supported value types are text (`T`), number (`N`), date (`D`) and enum (`L`).

## Data model and limitations

| Object | Purpose |
|---|---|
| `ETGO_ATTR_DEF` | Tenant-owned definition with AD table, type and order. |
| `ETGO_ATTR_DEF_OPTION` | Enum choices for a definition. |
| `ETGO_ATTR_RECORD_VALUE` | Typed value identified by `(RECORD_ID, ETGO_ATTR_DEF_ID)`. |

`RECORD_ID` is intentionally polymorphic and has no foreign key to business records. This permits one value table to
serve multiple AD tables, while losing database-enforced referential integrity and delete cascade. Value writes resolve
the definition's table through `ModelProvider`/AD metadata, validate that the record exists, and enforce readable
client/organization scope. Direct SQL deletion of a business record can leave an orphan; lifecycle cleanup is a known
follow-up before production use. Tenant isolation remains enforced on definitions, options, values and grid reads.

A definition applies to every record of its target table. Custom fields V1 dropped the PoC's per-category scoping
(decision 2026-12-03): there is no categorizer configuration and no scope rows.

## NEO contract

- `GET /sws/neo/attribute-definition/attributeDefinition?attributeTargets=true` returns configured, readable target
  tables from active NEO metadata, with `tableId`, `tableName`, label, spec/entity URL and identifier property. The
  workbench uses this response to choose a target; it does not hardcode Product.
- Create a definition through `POST /sws/neo/attribute-definition/attributeDefinition` with `table` set to the chosen
  AD table ID and `dataType` in `T/N/D/L`.
- Create/update/delete a value through `/sws/neo/attribute-definition/attributeValue` with `recordId` and
  `attributeDefinition` (plus one typed value field). Direct list and get-by-ID reads of this endpoint are disabled:
  value reads are returned only inside the target entity's authorized `attrGrid=true` response. The workbench uses the
  value IDs from that response for update/delete. Enum options use `enumOption`.
- Read a generic entity grid with one paginated `GET` to that entity's metadata-provided URL plus `attrGrid=true`.
  Each row gets `_attributes[definitionId]`; the response includes `attributeGrid` definitions (with enum options).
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

The generic model uses `ETGO_ATTR_RECORD_VALUE` and `RECORD_ID`, with no foreign key to a business record. The PoC was
never deployed to any environment, so there is no data to migrate: the normal `update.database` creates the model.
