\set ON_ERROR_STOP on
BEGIN;
SET LOCAL tw.tenant_id='a0000000-0000-0000-0000-000000000001';
INSERT INTO tw.sku_version
SELECT tenant_id,sku_id,'2026-12-08 18:40:00+08'::timestamptz,'招牌饭','餐品',false FROM tw.sku WHERE code='RICE'
UNION ALL
SELECT tenant_id,sku_id,'2026-12-08 19:00:00+08','招牌饭','餐品',true FROM tw.sku WHERE code='RICE';
DO $$ BEGIN
    ASSERT (SELECT bool_and(stale) FROM tw.latest_metric WHERE source='demo');
    ASSERT NOT EXISTS(SELECT FROM tw.catalog_transition);
END $$;
COMMIT;
