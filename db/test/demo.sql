-- Standalone fixture for an empty test database. Never run on service startup.
\set ON_ERROR_STOP on
BEGIN;
\ir ../demo.sql
-- B's late shifts for the browser's adjacent second-precision windows.
SET LOCAL tw.tenant_id='a0000000-0000-0000-0000-000000000001';
INSERT INTO tw.store_calendar
SELECT tenant_id,store_id,business_date,2,region_id,
       ARRAY[tstzrange((business_date+time '10:00') AT TIME ZONE 'Asia/Shanghai',
                       (business_date+1)::timestamp AT TIME ZONE 'Asia/Shanghai')]
FROM tw.store_calendar JOIN tw.store USING(tenant_id,store_id,region_id)
WHERE code='B' AND business_date IN ('2026-12-02','2026-12-09');
-- Target planning has its own tenant so future calendars never invalidate the report fixtures.
SET LOCAL tw.tenant_id='c0000000-0000-0000-0000-000000000003';
INSERT INTO tw.tenant VALUES (tw.current_tenant(),'目标企业');
INSERT INTO tw.region(tenant_id,code,name) VALUES (tw.current_tenant(),'PLAN','目标区');
-- The store IDs intentionally contain the same digits as the amount in the replay test.
INSERT INTO tw.store(tenant_id,region_id,store_id,code,name,statistics_start)
SELECT tenant_id,region_id,id,code_id,code_id||' 店',start_date
FROM tw.region CROSS JOIN (VALUES
    ('c0000000-0000-4000-8200-000000000001'::uuid,'T1',date '2020-01-01'),
    ('c0000000-0000-4000-8200-000000000002'::uuid,'T2',date '2099-01-02')
) shops(id,code_id,start_date);
INSERT INTO tw.store_calendar(tenant_id,store_id,business_date,revision,region_id,shift_hours)
SELECT tenant_id,store_id,day,1,region_id,CASE WHEN day=date '2099-01-04' THEN '{}'::tstzrange[]
    ELSE ARRAY[tstzrange((day+time '10:00') AT TIME ZONE 'Asia/Shanghai',
                         (day+time '20:00') AT TIME ZONE 'Asia/Shanghai')] END
FROM tw.store CROSS JOIN (SELECT date '2099-01-01'+n AS day FROM generate_series(0,3) n
    UNION SELECT (clock_timestamp() AT TIME ZONE 'Asia/Shanghai')::date) days;
COMMIT;
