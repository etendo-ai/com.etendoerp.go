-- PostgreSQL only. Run this transaction manually before update.database/export.database for ETP-5977.
-- It preserves existing Product values and category scopes while moving them in place
-- to the generic table/column names. The PoC supports text, number, date, and enum values.
BEGIN;

DO $$
DECLARE
  old_values_exists boolean;
  new_values_exists boolean;
  old_scopes_exists boolean;
  rename_item record;
BEGIN
  SELECT to_regclass('public.etgo_product_attr_val') IS NOT NULL INTO old_values_exists;
  SELECT to_regclass('public.etgo_attr_record_value') IS NOT NULL INTO new_values_exists;
  SELECT to_regclass('public.etgo_attr_def_category') IS NOT NULL INTO old_scopes_exists;

  IF old_values_exists AND new_values_exists THEN
    RAISE EXCEPTION 'Both ETGO_PRODUCT_ATTR_VAL and ETGO_ATTR_RECORD_VALUE exist; reconcile them before ETP-5977 migration';
  END IF;
  IF NOT old_scopes_exists THEN
    RAISE EXCEPTION 'ETGO_ATTR_DEF_CATEGORY is missing; cannot verify scope migration';
  END IF;

  IF old_values_exists THEN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_product_attr_val' AND column_name='m_product_id') THEN
      RAISE EXCEPTION 'Legacy ETGO_PRODUCT_ATTR_VAL has no M_PRODUCT_ID column; inspect its schema before migration';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_product_attr_val' AND column_name='etgo_product_attr_val_id') THEN
      RAISE EXCEPTION 'Legacy ETGO_PRODUCT_ATTR_VAL has no ETGO_PRODUCT_ATTR_VAL_ID primary-key column; inspect its schema before migration';
    END IF;
    IF NOT EXISTS (
      SELECT 1 FROM information_schema.table_constraints tc
      JOIN information_schema.key_column_usage kcu
        ON tc.constraint_catalog = kcu.constraint_catalog
       AND tc.constraint_schema = kcu.constraint_schema
       AND tc.constraint_name = kcu.constraint_name
      WHERE tc.table_schema='public' AND tc.table_name='etgo_product_attr_val'
        AND tc.constraint_type='PRIMARY KEY' AND kcu.column_name='etgo_product_attr_val_id'
    ) THEN
      RAISE EXCEPTION 'ETGO_PRODUCT_ATTR_VAL_ID is not the legacy primary key; inspect the table before migration';
    END IF;
    IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_product_attr_val' AND column_name='value_bpartner_id') THEN
      IF EXISTS (SELECT 1 FROM public.etgo_product_attr_val WHERE value_bpartner_id IS NOT NULL) THEN
        RAISE EXCEPTION 'Legacy reference-type values exist in VALUE_BPARTNER_ID; export or resolve them before migrating to the T/N/D/L PoC';
      END IF;
    END IF;
    ALTER TABLE public.etgo_product_attr_val RENAME TO etgo_attr_record_value;
    ALTER TABLE public.etgo_attr_record_value RENAME COLUMN etgo_product_attr_val_id TO etgo_attr_record_value_id;
    ALTER TABLE public.etgo_attr_record_value RENAME COLUMN m_product_id TO record_id;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_product_fk;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_uq;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_bpartner_fk;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_onevalue_chk;
    ALTER TABLE public.etgo_attr_record_value DROP COLUMN IF EXISTS value_bpartner_id;
  ELSE
    IF NOT new_values_exists THEN
      RAISE EXCEPTION 'Neither legacy nor generic attribute-value table exists';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_attr_record_value' AND column_name='record_id') THEN
      RAISE EXCEPTION 'Generic attribute-value table has no RECORD_ID column';
    END IF;
  END IF;

  IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_attr_record_value' AND column_name='value_bpartner_id') THEN
    IF EXISTS (SELECT 1 FROM public.etgo_attr_record_value WHERE value_bpartner_id IS NOT NULL) THEN
      RAISE EXCEPTION 'Legacy reference-type values exist in VALUE_BPARTNER_ID; export or resolve them before migrating to the T/N/D/L PoC';
    END IF;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_bpartner_fk;
    ALTER TABLE public.etgo_attr_record_value DROP CONSTRAINT IF EXISTS etgo_pav_onevalue_chk;
    ALTER TABLE public.etgo_attr_record_value DROP COLUMN value_bpartner_id;
  END IF;

  FOR rename_item IN
    SELECT * FROM (VALUES
      ('etgo_product_attr_val_key', 'etgo_attr_record_value_key'),
      ('etgo_pav_def_fk', 'etgo_arv_def_fk'),
      ('etgo_product_at_val_client_fk', 'etgo_arv_client_fk'),
      ('etgo_product_attr_val_org_fk', 'etgo_attr_record_value_org_fk'),
      ('etgo_product_attr_val_act_chk', 'etgo_attr_record_value_act_chk')
    ) AS names(old_name, new_name)
  LOOP
    IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='public.etgo_attr_record_value'::regclass AND conname=rename_item.old_name)
       AND EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='public.etgo_attr_record_value'::regclass AND conname=rename_item.new_name) THEN
      RAISE EXCEPTION 'Both constraint names % and % exist on ETGO_ATTR_RECORD_VALUE', rename_item.old_name, rename_item.new_name;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid='public.etgo_attr_record_value'::regclass AND conname=rename_item.old_name) THEN
      EXECUTE format('ALTER TABLE public.etgo_attr_record_value RENAME CONSTRAINT %I TO %I', rename_item.old_name, rename_item.new_name);
    END IF;
  END LOOP;

  FOR rename_item IN
    SELECT * FROM (VALUES
      ('etgo_pav_num_idx', 'etgo_arv_num_idx'),
      ('etgo_pav_txt_idx', 'etgo_arv_txt_idx'),
      ('etgo_pav_date_idx', 'etgo_arv_date_idx')
    ) AS names(old_name, new_name)
  LOOP
    IF EXISTS (SELECT 1 FROM pg_class WHERE relkind='i' AND relnamespace='public'::regnamespace AND relname=rename_item.old_name)
       AND EXISTS (SELECT 1 FROM pg_class WHERE relkind='i' AND relnamespace='public'::regnamespace AND relname=rename_item.new_name) THEN
      RAISE EXCEPTION 'Both index names % and % exist in public schema', rename_item.old_name, rename_item.new_name;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_class WHERE relkind='i' AND relnamespace='public'::regnamespace AND relname=rename_item.old_name) THEN
      IF NOT EXISTS (
        SELECT 1 FROM pg_index i JOIN pg_class idx ON idx.oid=i.indexrelid
        WHERE i.indrelid='public.etgo_attr_record_value'::regclass AND idx.relname=rename_item.old_name
      ) THEN
        RAISE EXCEPTION 'Index % exists but is not attached to ETGO_ATTR_RECORD_VALUE', rename_item.old_name;
      END IF;
      EXECUTE format('ALTER INDEX public.%I RENAME TO %I', rename_item.old_name, rename_item.new_name);
    END IF;
  END LOOP;

  IF EXISTS (SELECT 1 FROM public.etgo_attr_record_value WHERE record_id IS NULL) THEN
    RAISE EXCEPTION 'Attribute values contain null RECORD_ID after legacy rename; update cancelled';
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.etgo_attr_record_value
    GROUP BY record_id, etgo_attr_def_id HAVING count(*) > 1
  ) THEN
    RAISE EXCEPTION 'Duplicate (RECORD_ID, ETGO_ATTR_DEF_ID) values found; resolve duplicates before migration';
  END IF;

  IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_attr_def_category' AND column_name='m_product_category_id') THEN
    IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema='public' AND table_name='etgo_attr_def_category' AND column_name='value_id') THEN
      IF EXISTS (SELECT 1 FROM public.etgo_attr_def_category WHERE value_id IS NOT NULL AND m_product_category_id IS NOT NULL AND value_id <> m_product_category_id) THEN
        RAISE EXCEPTION 'Conflicting VALUE_ID and M_PRODUCT_CATEGORY_ID scope values found; update cancelled';
      END IF;
      UPDATE public.etgo_attr_def_category SET value_id = m_product_category_id WHERE value_id IS NULL;
      ALTER TABLE public.etgo_attr_def_category DROP CONSTRAINT IF EXISTS etgo_attr_def_cat_pc_fk;
      ALTER TABLE public.etgo_attr_def_category DROP CONSTRAINT IF EXISTS etgo_attr_def_cat_uq;
      ALTER TABLE public.etgo_attr_def_category DROP COLUMN m_product_category_id;
    ELSE
      ALTER TABLE public.etgo_attr_def_category RENAME COLUMN m_product_category_id TO value_id;
      ALTER TABLE public.etgo_attr_def_category DROP CONSTRAINT IF EXISTS etgo_attr_def_cat_pc_fk;
      ALTER TABLE public.etgo_attr_def_category DROP CONSTRAINT IF EXISTS etgo_attr_def_cat_uq;
    END IF;
  END IF;

  IF EXISTS (SELECT 1 FROM public.etgo_attr_def_category WHERE value_id IS NULL) THEN
    RAISE EXCEPTION 'Category-scope rows contain null VALUE_ID; resolve them before migration';
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.etgo_attr_def_category
    GROUP BY etgo_attr_def_id, value_id HAVING count(*) > 1
  ) THEN
    RAISE EXCEPTION 'Duplicate (ETGO_ATTR_DEF_ID, VALUE_ID) scope rows found; resolve duplicates before migration';
  END IF;

  -- A definition with explicit scope rows is not global in the generic contract.
  UPDATE public.etgo_attr_def d
     SET isglobal='N'
   WHERE d.isglobal='Y'
     AND EXISTS (SELECT 1 FROM public.etgo_attr_def_category s WHERE s.etgo_attr_def_id=d.etgo_attr_def_id);
  IF EXISTS (
    SELECT 1 FROM public.etgo_attr_def d
    WHERE d.isglobal='Y'
      AND EXISTS (SELECT 1 FROM public.etgo_attr_def_category s WHERE s.etgo_attr_def_id=d.etgo_attr_def_id)
  ) THEN
    RAISE EXCEPTION 'Scoped definitions still have ISGLOBAL=Y after migration backfill';
  END IF;
END $$;

COMMIT;
