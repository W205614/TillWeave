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
COMMIT;
