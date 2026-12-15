from dataclasses import dataclass
from uuid import UUID

from psycopg.types.json import Jsonb

from worker.delivery import scope
from worker.metrics import Window, sales

DEFINITION = 2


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
    for item in sorted(candidates, key=lambda c: (c.store_id, c.window.source,
                                                   c.window.start, c.window.end)):
        w = item.window
        if item.tenant != tenant:
            raise LookupError("store unavailable")
        store_id, = conn.execute("SELECT tw.lock_active_store(%s)", (w.store,)).fetchone()
        if store_id != item.store_id:
            raise LookupError("store unavailable")
        generation, = conn.execute("SELECT tw.lock_generation(%s)", (store_id,)).fetchone()
        if generation != item.generation:
            raise StaleInput(w.store)
        key = (store_id, w.source, w.start, w.end, DEFINITION, generation)
        conn.execute("""
            INSERT INTO tw.metric_version
                (tenant_id,store_id,source,starts_at,ends_at,definition,generation,result)
            VALUES (tw.current_tenant(),%s,%s,%s,%s,%s,%s,%s)
            ON CONFLICT DO NOTHING
        """, (*key, Jsonb(item.result)))
        versions[w], = conn.execute("""
            SELECT version_id FROM tw.metric_version
            WHERE store_id=%s AND source=%s AND starts_at=%s AND ends_at=%s
              AND definition=%s AND generation=%s
        """, key).fetchone()
    return versions
