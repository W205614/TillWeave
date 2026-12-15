\set ON_ERROR_STOP on
SET plpgsql.check_asserts = on;
BEGIN;
SET LOCAL tw.tenant_id='00000000-0000-0000-0000-000000000001';
INSERT INTO tw.sku(tenant_id,code) VALUES (tw.current_tenant(),'RICE');
INSERT INTO tw.sku_version
    SELECT tenant_id,sku_id,timestamptz '2026-11-01 00:00+08','Rice','old',true FROM tw.sku
    UNION ALL
    SELECT tenant_id,sku_id,'2026-12-01 18:00+08','Rice','new',true FROM tw.sku;
INSERT INTO tw.store_calendar
    SELECT tenant_id, store_id, d, 1, region_id,
        ARRAY[tstzrange('2026-12-01 22:00+08','2026-12-02 02:00+08')]
    FROM tw.store CROSS JOIN (VALUES (date '2026-12-01'), (date '2026-12-02')) days(d);
INSERT INTO tw.region(tenant_id,code,name) VALUES (tw.current_tenant(),'S','south');
UPDATE tw.store SET region_id=(SELECT region_id FROM tw.region WHERE code='S');
DO $$
BEGIN
    ASSERT (SELECT count(*) FROM tw.calendar_day WHERE region_id=(SELECT region_id FROM tw.region WHERE code='R'))=2;
    ASSERT (SELECT open_hours FROM tw.calendar_day WHERE business_date='2026-12-01')
        = '{["2026-12-01 22:00+08","2026-12-02 00:00+08")}'::tstzmultirange;
    ASSERT (SELECT open_hours FROM tw.calendar_day WHERE business_date='2026-12-02')
        = '{["2026-12-02 00:00+08","2026-12-02 02:00+08")}'::tstzmultirange;
    ASSERT (SELECT category FROM tw.sku_version WHERE effective_at <= '2026-12-01 17:59+08'
            ORDER BY effective_at DESC LIMIT 1)='old';
    ASSERT (SELECT category FROM tw.sku_version WHERE effective_at <= '2026-12-01 18:00+08'
            ORDER BY effective_at DESC LIMIT 1)='new';
    BEGIN
        INSERT INTO tw.store_calendar SELECT tenant_id,store_id,'2026-12-02',2,region_id,
            ARRAY[tstzrange('2026-12-02 12:00+08','2026-12-02 13:00+08','[]')] FROM tw.store;
        RAISE EXCEPTION 'closed upper bound accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
END $$;
INSERT INTO tw.store_calendar SELECT tenant_id,store_id,'2026-12-02',2,region_id,'{}' FROM tw.store;
DO $$ BEGIN
    ASSERT (SELECT isempty(open_hours) FROM tw.calendar_day WHERE business_date='2026-12-02');
    ASSERT (SELECT count(*) FROM tw.store_calendar)=3;
END $$;
INSERT INTO tw.store_calendar SELECT tenant_id,store_id,'2026-12-03',1,region_id,
    ARRAY[tstzrange('2026-12-03 10:00+08','2026-12-03 12:00+08'),
          tstzrange('2026-12-03 12:00+08','2026-12-03 14:00+08')] FROM tw.store;
DO $$ BEGIN
    ASSERT (SELECT cardinality(shift_hours)=2 AND open_hours =
        '{["2026-12-03 10:00+08","2026-12-03 14:00+08")}'::tstzmultirange
        FROM tw.calendar_day WHERE business_date='2026-12-03');
    BEGIN
        INSERT INTO tw.store_calendar SELECT tenant_id,store_id,'2026-12-03',2,region_id,
            ARRAY[tstzrange('2026-12-03 10:00+08','2026-12-03 12:01+08'),
                  tstzrange('2026-12-03 12:00+08','2026-12-03 14:00+08')] FROM tw.store;
        RAISE EXCEPTION 'overlapping shifts accepted';
    EXCEPTION WHEN check_violation THEN NULL;
    END;
END $$;
SET LOCAL tw.tenant_id='00000000-0000-0000-0000-000000000002';
INSERT INTO tw.sku(tenant_id,code) VALUES (tw.current_tenant(),'RICE');
DO $$ BEGIN
    ASSERT (SELECT count(*) FROM tw.sku)=1;
    ASSERT NOT EXISTS(SELECT FROM tw.sku_version);
    ASSERT NOT EXISTS(SELECT FROM tw.calendar_day);
END $$;
ROLLBACK;
