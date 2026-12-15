-- Only return conflicts and reconciliation decisions. Do not grant the API access to raw events.
CREATE FUNCTION tw.day_conflicts(locations uuid[], first_day date, last_day date)
RETURNS TABLE (store_id uuid, business_date date, closed_conflict boolean, outside_hours boolean)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    WITH cash AS (
        SELECT f.tenant_id,f.store_id,f.source,f.occurred_at,
               (f.occurred_at AT TIME ZONE 'Asia/Shanghai')::date business_date
        FROM tw.current_fact f WHERE f.tenant_id=tw.current_tenant() AND f.store_id=ANY(locations)
          AND f.kind IN ('payment','refund')
          AND f.occurred_at>=first_day::timestamp AT TIME ZONE 'Asia/Shanghai'
          AND f.occurred_at<(last_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'
    )
    SELECT f.store_id,f.business_date,isempty(d.open_hours),
           bool_or(f.source=p.source AND NOT (d.open_hours @> f.occurred_at))
    FROM cash f JOIN tw.calendar_day d USING(tenant_id,store_id,business_date)
    LEFT JOIN LATERAL (
        SELECT source FROM tw.primary_source p WHERE p.tenant_id=f.tenant_id AND p.store_id=f.store_id
          AND p.effective_date<=f.business_date ORDER BY effective_date DESC LIMIT 1
    ) p ON true
    GROUP BY f.store_id,f.business_date,d.open_hours
    HAVING isempty(d.open_hours) OR bool_or(f.source=p.source AND NOT (d.open_hours @> f.occurred_at))
$$;
REVOKE ALL ON FUNCTION tw.day_conflicts(uuid[],date,date) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.day_conflicts(uuid[],date,date) TO tw_api;

-- Reconcile exact-window source totals against deduplicated postings for that version.
CREATE FUNCTION tw.reconciled_windows(locations uuid[], first_day date, last_day date, metric integer)
RETURNS TABLE (version_id uuid)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    SELECT m.version_id FROM tw.latest_metric m
    CROSS JOIN LATERAL jsonb_array_elements_text(m.result->'deliveries') linked(id)
    JOIN tw.delivery d ON d.tenant_id=m.tenant_id AND d.store_id=m.store_id
        AND d.source=m.source AND d.delivery_id=linked.id::uuid
    CROSS JOIN LATERAL jsonb_array_elements(d.manifest->'files') f
    WHERE m.tenant_id=tw.current_tenant() AND m.store_id=ANY(locations)
      AND m.definition=metric AND NOT m.stale
      AND m.starts_at>=first_day::timestamp AT TIME ZONE 'Asia/Shanghai'
      AND m.starts_at<(last_day+1)::timestamp AT TIME ZONE 'Asia/Shanghai'
      AND (d.manifest->>'start')::timestamptz=m.starts_at AND (d.manifest->>'end')::timestamptz=m.ends_at
    GROUP BY m.version_id
    HAVING sum((f->>'amount_fen')::numeric) FILTER (WHERE f->>'file' LIKE 'payment-%')=max((m.result->>'paid_fen')::numeric)
       AND sum((f->>'amount_fen')::numeric) FILTER (WHERE f->>'file' LIKE 'refund-%')=max((m.result->>'refund_fen')::numeric)
$$;
REVOKE ALL ON FUNCTION tw.reconciled_windows(uuid[],date,date,integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.reconciled_windows(uuid[],date,date,integer) TO tw_api;
