-- Standalone fixture for an empty test database. Never run on service startup.
\set ON_ERROR_STOP on
BEGIN;
DO $$
DECLARE
    company uuid;
    branch uuid;
    location uuid;
    product text;
    shop text;
    stores text[];
BEGIN
    FOREACH company IN ARRAY ARRAY['a0000000-0000-0000-0000-000000000001'::uuid,
                                   'b0000000-0000-0000-0000-000000000002'::uuid] LOOP
        PERFORM set_config('tw.tenant_id', company::text, true);
        stores := CASE WHEN company::text LIKE 'a%' THEN ARRAY['A','B','C'] ELSE ARRAY['A'] END;
        INSERT INTO tw.tenant VALUES (company, CASE cardinality(stores) WHEN 3 THEN '甲企业' ELSE '乙企业' END);
        INSERT INTO tw.region(tenant_id,code,name) VALUES (company,'E','东区') RETURNING region_id INTO branch;
        FOREACH shop IN ARRAY stores LOOP
            IF shop='C' THEN
                INSERT INTO tw.region(tenant_id,code,name) VALUES (company,'W','西区') RETURNING region_id INTO branch;
            END IF;
            INSERT INTO tw.store(tenant_id,region_id,code,name)
                VALUES (company,branch,shop,shop || ' 店') RETURNING store_id INTO location;
            INSERT INTO tw.store_calendar
                SELECT company,location,date '2026-12-01'+n,1,branch,
                    ARRAY[tstzrange(('2026-12-01 10:00+08'::timestamptz + n*interval '24 hours'),
                                    ('2026-12-01 22:00+08'::timestamptz + n*interval '24 hours'))]
                FROM generate_series(0,14) n;
        END LOOP;
        FOREACH product IN ARRAY ARRAY['RICE','OTHER'] LOOP
            INSERT INTO tw.sku(tenant_id,code) VALUES (company,product);
            INSERT INTO tw.sku_version
                SELECT company,sku_id,'2026-12-01 00:00+08',
                    CASE product WHEN 'RICE' THEN '招牌饭' ELSE '其他餐品' END,'餐品',true
                FROM tw.sku WHERE code=product;
        END LOOP;
    END LOOP;
END $$;
COMMIT;
