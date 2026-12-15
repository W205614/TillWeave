from dataclasses import dataclass
from uuid import UUID

from psycopg.types.json import Jsonb

from worker.declines import evaluate, lock_store
from worker.delivery import scope
from worker.metrics import Window, sales

DEFINITION = 3


class StaleInput(Exception):
    """A concurrent change invalidated the calculation."""


@dataclass(frozen=True)
class Candidate:
    tenant: UUID
    store_id: UUID
    window: Window
    generation: int
    result: dict


def calculate(conn, tenant, windows):
    with conn.transaction():
        conn.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        scope(conn, tenant)
        candidates = []
        for window in windows:
            current = conn.execute("""
                SELECT store_id,generation FROM tw.store
                JOIN tw.input_clock USING (tenant_id,store_id)
                JOIN tw.tenant USING (tenant_id)
                JOIN tw.region USING (tenant_id,region_id)
                WHERE tw.store.code=%s AND tw.store.active AND tw.tenant.active AND tw.region.active
            """, (window.store,)).fetchone()
            if current is None:
                raise LookupError("store unavailable")
            store_id, generation = current
            candidates.append(Candidate(tenant, store_id, window, generation,
                                        sales(conn, store_id, window)))
        return candidates


def publish(conn, tenant, candidates):
    with conn.transaction():
        scope(conn, tenant)
        return publish_locked(conn, tenant, candidates)


def publish_locked(conn, tenant, candidates):
    versions = {}
    locked = None
    for item in sorted(candidates, key=lambda c: (c.store_id, c.window.source,
                                                   c.window.start, c.window.end)):
        w = item.window
        if item.tenant != tenant:
            raise LookupError("store unavailable")
        store_id, = conn.execute("SELECT tw.lock_active_store(%s)", (w.store,)).fetchone()
        if store_id != item.store_id:
            raise LookupError("store unavailable")
        if locked != store_id:
            lock_store(conn, tenant, store_id)
            locked = store_id
        generation, = conn.execute("SELECT tw.lock_generation(%s)", (store_id,)).fetchone()
        if generation != item.generation:
            raise StaleInput(w.store)
        key = (store_id, w.source, w.start, w.end, DEFINITION, generation)
        inserted = conn.execute("""
            INSERT INTO tw.metric_version
                (tenant_id,store_id,source,starts_at,ends_at,definition,generation,result)
            VALUES (tw.current_tenant(),%s,%s,%s,%s,%s,%s,%s)
            ON CONFLICT DO NOTHING RETURNING version_id
        """, (*key, Jsonb(item.result))).fetchone()
        if inserted:
            versions[w], = inserted
            link_events(conn, versions[w], store_id, w)
            continue
        versions[w], = conn.execute("""
            SELECT version_id FROM tw.metric_version
            WHERE store_id=%s AND source=%s AND starts_at=%s AND ends_at=%s
              AND definition=%s AND generation=%s
        """, key).fetchone()
    evaluate(conn, versions.values())
    return versions


def link_events(conn, version, store_id, window):
    # Caller holds the same input generation lock as the metric insert.
    conn.execute("""
        WITH facts AS MATERIALIZED (
            SELECT * FROM tw.current_fact WHERE store_id=%s AND source=%s
        ), relevant AS (
            SELECT DISTINCT order_id FROM facts
            WHERE kind IN ('payment','refund') AND occurred_at >= %s AND occurred_at < %s
        ), payments AS (
            SELECT order_id,
                   CASE WHEN min(occurred_at)=max(occurred_at) THEN min(occurred_at) END sale_at,
                   bool_or(occurred_at >= %s AND occurred_at < %s) paid_here
            FROM facts JOIN relevant USING(order_id)
            WHERE kind='payment' GROUP BY order_id
        )
        INSERT INTO tw.event_link(tenant_id,version_id,delivery_id,kind,event_key,sale_at,catalog_at)
        SELECT f.tenant_id,%s,f.delivery_id,f.kind,f.event_key,p.sale_at,
               (SELECT max(v.effective_at) FROM tw.sku_version v
                WHERE v.sku_id=f.sku_id AND v.effective_at<=coalesce(f.occurred_at,p.sale_at))
        FROM facts f LEFT JOIN payments p USING(order_id)
        WHERE (f.kind='payment' AND p.order_id IS NOT NULL)
           OR (f.kind='line' AND p.paid_here)
           OR (f.kind IN ('refund','inventory') AND f.occurred_at >= %s AND f.occurred_at < %s)
    """, (store_id, window.source, window.start, window.end, window.start, window.end,
          version, window.start, window.end))
    conn.execute("""
        INSERT INTO tw.catalog_transition(tenant_id,version_id,sku_id,effective_at)
        SELECT v.tenant_id,%s,v.sku_id,v.effective_at
        FROM tw.sku_version v JOIN tw.sku s USING(tenant_id,sku_id)
        WHERE v.effective_at>%s AND v.effective_at<%s AND EXISTS (
            SELECT FROM tw.version_event e WHERE e.version_id=%s
              AND e.kind='inventory' AND e.sku=s.code
        )
    """, (version,window.start,window.end,version))
