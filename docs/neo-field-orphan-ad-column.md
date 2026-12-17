# ETGO_SF_FIELD rows whose AD_COLUMN does not exist (ETP-6814)

`NeoFieldFilter` skips an `ETGO_SF_FIELD` whose `AD_COLUMN` row is missing, so one orphan does not
disable the filter of the whole entity (ETP-6703). The skip is reported at **ERROR**, once per
(field, column) per hour per JVM, so the Datadog monitor "etendo-core: error NUEVO" picks it up:

```
Skipping ETGO_SF_FIELD: its AD_COLUMN row does not exist [etgoSfFieldId=<id> adColumnId=<id> sfEntity=<name> dalEntity=<name> activeFields=<n>]
```

`activeFields` is the number of the entity's active fields that were NOT orphans.

## Find the orphans (read-only, SELECT only)

```sql
SELECT f.etgo_sf_field_id, f.ad_column_id, e.name AS sf_entity, f.java_qualifier, f.isactive
  FROM etgo_sf_field f
  JOIN etgo_sf_entity e ON e.etgo_sf_entity_id = f.etgo_sf_entity_id
  LEFT JOIN ad_column c ON c.ad_column_id = f.ad_column_id
 WHERE f.ad_column_id IS NOT NULL
   AND c.ad_column_id IS NULL
 ORDER BY e.name, f.ad_column_id;
```

Production case (entity `header`):

```sql
SELECT f.etgo_sf_field_id, f.isactive, e.name
  FROM etgo_sf_field f
  JOIN etgo_sf_entity e ON e.etgo_sf_entity_id = f.etgo_sf_entity_id
 WHERE f.ad_column_id = 'AB30E5080A2D4BE89A3BDC0D2F9D09B4';

SELECT count(*) FROM ad_column WHERE ad_column_id = 'AB30E5080A2D4BE89A3BDC0D2F9D09B4'; -- expect 0
```

## Fixing the data (done by the data owner, never by this ticket)

1. If the column should exist (removed or renumbered by a partial `update.database`): re-run
   `update.database` on that environment to restore the `AD_COLUMN`, then re-run the query.
2. Otherwise repoint the field to the right column, or deactivate / delete the `ETGO_SF_FIELD`.

## Proposed Datadog monitor (not created: the pipeline has no Datadog write access)

- Query: `logs("service:etendo-core status:error \"AD_COLUMN row does not exist\"").index("*").rollup("count").last("15m") > 0`
- Optional pipeline category `error_known=neo-field-missing-column` matching the stable prefix
  `Skipping ETGO_SF_FIELD: its AD_COLUMN row does not exist`.
- Until then, monitor 125091582 ("error NUEVO") already matches any ERROR not classified as a known error (`@etendo.error_known:nuevo`).
