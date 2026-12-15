import hashlib
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from psycopg.types.json import Jsonb

from worker.quality import Batch, QualityError, validate


@dataclass(frozen=True)
class Receipt:
    delivery_id: UUID
    missing: tuple[str, ...]
    late: bool
    received: dict[str, datetime]


def scope(conn, tenant):
    conn.execute("SELECT set_config('tw.tenant_id', %s, true)", (str(tenant),))


def receive(conn, tenant: UUID, stores: set[str], manifest: bytes, uploads: dict[str, bytes],
            *, continuous_inventory=False):
    """Use an idle worker connection and the job's authorized scope."""
    try:
        batch = validate(manifest, uploads, stores)
        with conn.transaction():
            scope(conn, tenant)
            accepted_at, = conn.execute("SELECT clock_timestamp()").fetchone()
            return save(conn, batch, accepted_at, continuous_inventory=continuous_inventory)
    except QualityError as error:
        with conn.transaction():
            scope(conn, tenant)
            conn.execute("""
                INSERT INTO tw.delivery_error
                    (tenant_id,manifest_digest,filename,row_number,reason)
                VALUES (tw.current_tenant(),%s,%s,%s,%s)
            """, (hashlib.sha256(manifest).hexdigest(), error.file, error.row, error.reason))
        raise


def save(conn, batch: Batch, accepted_at, *, continuous_inventory=False):
    data = batch.manifest
    store, = conn.execute("SELECT tw.lock_active_store(%s)", (data["store"],)).fetchone()
    if store is None:
        raise QualityError("manifest.json", 0, "inactive or unknown store")
    key = (store, data["source"], data["batch"], data["revision"])
    inserted = conn.execute("""
        INSERT INTO tw.delivery(tenant_id,store_id,source,batch,revision,digest,manifest,received_at)
        VALUES (tw.current_tenant(),%s,%s,%s,%s,%s,%s,%s) ON CONFLICT DO NOTHING
    """, (*key, batch.digest, Jsonb(data), accepted_at)).rowcount
    delivery_id, digest = conn.execute("""
        SELECT delivery_id, digest FROM tw.delivery
        WHERE store_id=%s AND source=%s AND batch=%s AND revision=%s
    """, key).fetchone()
    if digest != batch.digest:
        raise QualityError("manifest.json", 0, "revision conflict")

    # Serialize supplements for one delivery, including disjoint shards.
    conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,0))", (str(delivery_id),))
    saved = {}
    received = {}
    for name, digest, stamp in conn.execute("""
        SELECT filename,digest,received_at FROM tw.delivery_part WHERE delivery_id=%s
    """, (delivery_id,)):
        saved[name] = digest
        received[name] = stamp
    for name, part in batch.parts.items():
        if name in saved:
            if saved[name] != part.digest:
                raise QualityError(name, 0, "content conflict")
            continue
        conn.execute("""
            INSERT INTO tw.delivery_part(tenant_id,delivery_id,filename,digest,content,received_at)
            VALUES (tw.current_tenant(),%s,%s,%s,%s,%s)
        """, (delivery_id, name, part.digest, part.content, accepted_at))
        received[name] = accepted_at
    # A replay must never certify inventory previously supplied by an ordinary upload.
    if inserted and continuous_inventory and any(n.startswith("inventory-") for n in batch.parts) and not any(
            n.startswith("inventory-") for n in batch.missing):
        conn.execute("""
            INSERT INTO tw.continuous_inventory(tenant_id,delivery_id) VALUES (tw.current_tenant(),%s)
        """, (delivery_id,))
    missing = tuple(name for name in batch.missing if name not in saved)
    last = accepted_at if missing else max(received.values())
    return Receipt(delivery_id, missing, last > datetime.fromisoformat(data["deadline"]), received)
