\set ON_ERROR_STOP on
SET plpgsql.check_asserts = on;
BEGIN;
SET LOCAL ROLE tw_api;
SET LOCAL tw.tenant_id='00000000-0000-0000-0000-000000000001';
INSERT INTO tw.member(tenant_id,account_id,role)
VALUES (tw.current_tenant(),tw.register_account('calendar_admin','disabled'),'ADMIN');
INSERT INTO tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id)
SELECT tenant_id,store_id,v,starts,src,'NONE',account_id FROM tw.store JOIN tw.member USING(tenant_id)
CROSS JOIN (VALUES (1,date '2026-12-01','old'),(2,'2026-12-03','new')) sources(v,starts,src);
INSERT INTO tw.store_calendar
SELECT tenant_id,store_id,d,1,region_id,
       ARRAY[tstzrange((d+time '10:00') AT TIME ZONE 'Asia/Shanghai',
                       (d+time '14:00') AT TIME ZONE 'Asia/Shanghai')]
FROM tw.store CROSS JOIN (SELECT date '2026-12-01'+n d FROM generate_series(0,4) n) days;
INSERT INTO tw.store_calendar SELECT tenant_id,store_id,'2026-12-05',2,region_id,'{}' FROM tw.store;

SET LOCAL ROLE tw_worker;
WITH events(src,id,v,kind,instant) AS (VALUES
    ('old','end',1,'payment',timestamptz '2026-12-01 14:00+08'),
    ('old','moved',1,'payment','2026-12-02 15:00+08'),
    ('old','moved',2,'payment','2026-12-03 00:00+08'),
    ('new','early',1,'payment','2026-12-02 15:00+08'),
    ('new','refund',1,'refund','2026-12-03 00:00+08'),
    ('old','retired',1,'payment','2026-12-04 15:00+08'),
    ('new','open',1,'payment','2026-12-04 10:00+08'),
    ('old','closed',1,'payment','2026-12-05 11:00+08'),
    ('new','no-calendar',1,'payment','2026-12-06 11:00+08')
), deliveries AS (
    INSERT INTO tw.delivery(tenant_id,store_id,source,batch,revision,digest,manifest)
    SELECT tenant_id,store_id,src,id,v,'test','{}' FROM tw.store CROSS JOIN events
    RETURNING *
)
INSERT INTO tw.observation(tenant_id,store_id,source,delivery_id,revision,kind,event_key,order_id,occurred_at,amount_fen)
SELECT tenant_id,store_id,source,delivery_id,revision,kind,id,id,instant,100
FROM deliveries d JOIN events e ON (d.source,d.batch,d.revision)=(e.src,e.id,e.v);

SET LOCAL ROLE tw_api;
DO $$
DECLARE
    locations uuid[] := ARRAY(SELECT store_id FROM tw.store);
BEGIN
    ASSERT NOT has_table_privilege('tw.observation','SELECT');
    ASSERT NOT has_function_privilege('tw_worker','tw.day_conflicts(uuid[],date,date)','EXECUTE');
    -- The correction moved to another day. Filtering observations first would revive revision 1.
    ASSERT NOT EXISTS (SELECT FROM tw.day_conflicts(locations,'2026-12-02','2026-12-02'));
    ASSERT (SELECT array_agg(business_date ORDER BY business_date)
            FROM tw.day_conflicts(locations,'2026-12-01','2026-12-06') WHERE outside_hours)
        = ARRAY[date '2026-12-01',date '2026-12-03'];
    -- A closed day conflicts even for a secondary source. A missing calendar is not a closure.
    ASSERT (SELECT array_agg(business_date)
            FROM tw.day_conflicts(locations,'2026-12-01','2026-12-06') WHERE closed_conflict)
        = ARRAY[date '2026-12-05'];
    ASSERT NOT EXISTS (SELECT FROM tw.day_conflicts('{}','2026-12-01','2026-12-06'));
    PERFORM set_config('tw.tenant_id','00000000-0000-0000-0000-000000000002',true);
    ASSERT NOT EXISTS (SELECT FROM tw.day_conflicts(locations,'2026-12-01','2026-12-06'));
END $$;
ROLLBACK;
