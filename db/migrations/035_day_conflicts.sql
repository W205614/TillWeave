-- Resolve the primary source once per store-day, then join cash on the full day key.
-- Keep the time bounds after current_fact selects the latest revision across dates.
CREATE OR REPLACE FUNCTION tw.day_conflicts(locations uuid[], first_day date, last_day date)
RETURNS TABLE (store_id uuid, business_date date, closed_conflict boolean, outside_hours boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    WITH cash AS MATERIALIZED (
        SELECT f.tenant_id,f.store_id,f.source,f.occurred_at,
               (f.occurred_at AT TIME ZONE 'Asia/Shanghai')::date business_date
        FROM tw.current_fact f WHERE f.tenant_id=tw.current_tenant() AND f.store_id=ANY(locations)
          AND f.kind IN ('payment','refund')
          AND f.occurred_at>=first_day::timestamp AT TIME ZONE 'Asia/Shanghai'
          AND f.occurred_at<(last_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'
    ), days AS MATERIALIZED (
        SELECT d.tenant_id,d.store_id,d.business_date,d.open_hours,p.source
        FROM tw.calendar_day d
        LEFT JOIN LATERAL (
            SELECT source FROM tw.primary_source p WHERE p.tenant_id=d.tenant_id AND p.store_id=d.store_id
              AND p.effective_date<=d.business_date ORDER BY effective_date DESC LIMIT 1
        ) p ON true
        WHERE d.tenant_id=tw.current_tenant() AND d.store_id=ANY(locations)
          AND d.business_date BETWEEN first_day AND last_day
    )
    SELECT f.store_id,f.business_date,isempty(d.open_hours),
           bool_or(f.source=d.source AND NOT (d.open_hours @> f.occurred_at))
    FROM cash f JOIN days d USING(tenant_id,store_id,business_date)
    GROUP BY f.store_id,f.business_date,d.open_hours
    HAVING isempty(d.open_hours) OR bool_or(f.source=d.source AND NOT (d.open_hours @> f.occurred_at))
$$;
