"""Evaluate store-wide declines in the metric publication transaction."""


def conclusion(current, baseline, drop_bps, min_orders):
    if current["exclusions"] or baseline["exclusions"]:
        return "pending"
    base = baseline["net_fen"]
    if base > 0 and baseline["orders"] >= min_orders:
        if (base - current["net_fen"]) * 10000 >= base * drop_bps:
            return "active"
    return "withdrawn"


def lock_store(conn, tenant, store):
    # Separate jobs can publish opposite sides of the same comparison.
    conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,2))", (f"{tenant}:{store}",))


def evaluate(conn, versions):
    # Coordinate with enterprise rule scheduling without blocking other stores.
    conn.execute("SELECT pg_advisory_xact_lock_shared(hashtextextended(tw.current_tenant()::text,3))")
    pairs = conn.execute("""
        WITH affected AS (
            SELECT DISTINCT m.store_id,m.source,m.definition,
                   m.starts_at+offset_time AS starts_at,m.ends_at+offset_time AS ends_at
            FROM tw.metric_version m
            CROSS JOIN (VALUES (interval '0'),(interval '168 hours')) offsets(offset_time)
            WHERE m.version_id=ANY(%s)
        )
        SELECT a.store_id,a.source,a.starts_at,a.ends_at,
               c.version_id,jsonb_build_object('exclusions',c.result->'exclusions','net_fen',c.result->'net_fen'),
               b.version_id,jsonb_build_object('exclusions',b.result->'exclusions','net_fen',b.result->'net_fen',
                                               'orders',b.result->'orders'),
               r.effective_on,r.drop_bps,r.min_orders,
               d.alert_id
        FROM affected a
        JOIN tw.input_clock i USING (store_id)
        JOIN tw.metric_version c USING (store_id,source,definition,starts_at,ends_at,generation)
        JOIN tw.metric_version b ON b.generation=c.generation AND b.store_id=a.store_id AND b.source=a.source
            AND b.definition=a.definition AND b.starts_at=a.starts_at-interval '168 hours'
            AND b.ends_at=a.ends_at-interval '168 hours'
        CROSS JOIN LATERAL (
            SELECT * FROM tw.decline_rule
            WHERE effective_on<=(a.starts_at AT TIME ZONE 'Asia/Shanghai')::date
            ORDER BY effective_on DESC LIMIT 1
        ) r
        LEFT JOIN tw.decline d ON d.store_id=a.store_id AND d.source=a.source
            AND d.starts_at=a.starts_at AND d.ends_at=a.ends_at
    """, (list(versions),)).fetchall()
    for store, source, start, end, now_id, now, base_id, base, rule, drop, minimum, alert in pairs:
        state = conclusion(now, base, drop, minimum)
        if alert is None:
            if state != "active":
                continue
            alert, = conn.execute("""
                INSERT INTO tw.decline(tenant_id,store_id,source,starts_at,ends_at)
                VALUES (tw.current_tenant(),%s,%s,%s,%s) RETURNING alert_id
            """, (store, source, start, end)).fetchone()
        conn.execute("""
            INSERT INTO tw.decline_evidence
                (tenant_id,alert_id,revision,current_id,baseline_id,effective_on,conclusion)
            SELECT tw.current_tenant(),%s,coalesce(max(revision),0)+1,%s,%s,%s,%s
            FROM tw.decline_evidence WHERE alert_id=%s
            ON CONFLICT (tenant_id,alert_id,current_id,baseline_id,effective_on) DO NOTHING
        """, (alert, now_id, base_id, rule, state, alert))
