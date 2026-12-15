from datetime import datetime
from typing import NamedTuple
from uuid import UUID

from worker.delivery import scope
from worker.metrics import Window
from worker.publication import DEFINITION, StaleInput, calculate, publish_locked


class Lease(NamedTuple):
    tenant: UUID
    job: UUID
    attempt: UUID
    expires: datetime


class LeaseLost(Exception):
    pass


def submit(conn, tenant, window, actor=None):
    with conn.transaction():
        scope(conn, tenant)
        store, = conn.execute("SELECT tw.lock_active_store(%s)", (window.store,)).fetchone()
        if store is None:
            raise LookupError("store unavailable")
        generation, = conn.execute("SELECT tw.lock_generation(%s)", (store,)).fetchone()
        key = (store, window.source, window.start, window.end, generation, DEFINITION)
        conn.execute("""
            INSERT INTO tw.recompute
                (tenant_id,store_id,source,starts_at,ends_at,generation,definition,requested_by)
            VALUES (tw.current_tenant(),%s,%s,%s,%s,%s,%s,%s) ON CONFLICT DO NOTHING
        """, (*key, actor))
        job, = conn.execute("""
            SELECT job_id FROM tw.recompute
            WHERE store_id=%s AND source=%s AND starts_at=%s AND ends_at=%s
              AND generation=%s AND definition=%s AND state IN ('queued','running','succeeded')
        """, key).fetchone()
        return job


def claim(conn):
    with conn.transaction():
        row = conn.execute("SELECT * FROM tw.claim_recompute()").fetchone()
        return Lease(*row) if row else None


def finish(conn, lease, state, version=None):
    row = conn.execute("""
        UPDATE tw.recompute SET state=%s, version_id=%s, lease_until=NULL
        WHERE job_id=%s AND state='running' AND attempt_id=%s AND lease_until>clock_timestamp()
        RETURNING job_id
    """, (state, version, lease.job, lease.attempt)).fetchone()
    if not row:
        raise LeaseLost()


def authorized(conn, actor, store):
    if actor is not None and not conn.execute(
            "SELECT tw.may_recompute(%s,%s)", (actor, store)).fetchone()[0]:
        raise PermissionError("recomputation permission revoked")


def execute(conn, lease):
    with conn.transaction():
        scope(conn, lease.tenant)
        job = conn.execute("""
            SELECT s.code,j.source,j.starts_at,j.ends_at,j.generation,j.definition,j.requested_by,j.store_id
            FROM tw.recompute j JOIN tw.store s USING (tenant_id,store_id)
            WHERE j.job_id=%s AND j.attempt_id=%s AND j.state='running'
              AND j.lease_until>clock_timestamp()
        """, (lease.job, lease.attempt)).fetchone()
        if not job:
            raise LeaseLost()
    window = Window(*job[:4])
    actor, store = job[6:]
    try:
        with conn.transaction():
            scope(conn, lease.tenant)
            authorized(conn, actor, store)
        candidates = calculate(conn, lease.tenant, [window])
        if job[4:6] != (candidates[0].generation, DEFINITION):
            raise StaleInput(window.store)
        with conn.transaction():
            scope(conn, lease.tenant)
            authorized(conn, actor, store)
            version = publish_locked(conn, lease.tenant, candidates)[window]
            # A failed final lease check rolls back the publication as well.
            finish(conn, lease, "succeeded", version)
            return version
    except StaleInput:
        with conn.transaction():
            scope(conn, lease.tenant)
            finish(conn, lease, "stale")
            submit(conn, lease.tenant, window, actor)
        raise
    except LeaseLost:
        raise
    except Exception:
        with conn.transaction():
            scope(conn, lease.tenant)
            finish(conn, lease, "failed")
        raise
