import json
from itertools import batched

from psycopg.types.json import Jsonb

from worker.delivery import scope
from worker.quality import QualityError, validate


def normalize(batch):
    events = {}
    for name, part in batch.parts.items():
        kind = name.split("-")[0]
        for number, row in enumerate(part.rows, 2):
            order = row.get("order_id")
            if kind == "payment":
                key, at = row["payment_id"], row["paid_at"]
            elif kind == "refund":
                key, at = row["refund_id"], row["refunded_at"]
            elif kind == "inventory":
                key, at = row["sku"] + ":" + row["changed_at"], row["changed_at"]
            else:
                key, at = order + ":" + row["line_id"], None
            value = (order, at, row.get("amount_fen"), row.get("sku"),
                     row.get("quantity", row.get("available")))
            if events.setdefault((kind, key), value) != value:
                raise QualityError(name, number, "inconsistent event")
    return events


def post(conn, tenant, stores, delivery_id):
    with conn.transaction():
        scope(conn, tenant)
        found = conn.execute("""
            SELECT d.store_id,d.manifest,d.digest FROM tw.delivery d
            JOIN tw.store s USING (tenant_id,store_id)
            WHERE d.delivery_id=%s AND s.code=ANY(%s)
        """, (delivery_id, list(stores))).fetchone()
        if not found:
            raise LookupError("delivery unavailable")
        store_id, manifest, digest = found
        files = dict(conn.execute("""
            SELECT filename,content FROM tw.delivery_part WHERE delivery_id=%s
        """, (delivery_id,)))

    try:
        batch = validate(json.dumps(manifest).encode(), files, stores)
        if batch.missing:
            return batch.missing
        events = normalize(batch)
        with conn.transaction():
            scope(conn, tenant)
            locked, = conn.execute("SELECT tw.lock_active_store(%s)", (manifest["store"],)).fetchone()
            if locked != store_id:
                raise QualityError("manifest.json", 0, "inactive or unknown store")
            # Publication and ingestion share this short per-store critical section.
            conn.execute("SELECT pg_advisory_xact_lock(hashtextextended(%s,1))",
                         (f"{tenant}:{store_id}",))
            if not conn.execute("""
                INSERT INTO tw.posting VALUES (tw.current_tenant(),%s)
                ON CONFLICT DO NOTHING RETURNING delivery_id
            """, (delivery_id,)).fetchone():
                return ()
            skus = {row[3] for row in events.values() if row[3] is not None}
            catalog = dict(conn.execute("SELECT code,sku_id FROM tw.sku WHERE code=ANY(%s)",
                                        (list(skus),)))
            if skus != catalog.keys():
                raise QualityError("manifest.json", 0, "unknown SKU")
            # COPY FROM cannot target an RLS-protected table.
            for chunk in batched(events.items(), 1000):
                rows = [{"kind": kind, "event_key": key, "order_id": order, "occurred_at": at,
                         "amount_fen": amount, "sku_id": str(catalog[sku]) if sku else None,
                         "units": units}
                        for (kind, key), (order, at, amount, sku, units) in chunk]
                conn.execute("""
                    INSERT INTO tw.observation
                    SELECT tw.current_tenant(), %s, %s, %s, %s, r.*
                    FROM jsonb_to_recordset(%s) AS r(kind text,event_key text,order_id text,
                        occurred_at timestamptz,amount_fen bigint,sku_id uuid,units bigint)
                """, (delivery_id,store_id,manifest["source"],manifest["revision"],Jsonb(rows)))
            conflict = conn.execute("""
                SELECT FROM tw.observation incoming JOIN tw.observation prior
                USING (tenant_id,store_id,source,kind,event_key,revision)
                WHERE incoming.delivery_id=%s AND prior.delivery_id<>incoming.delivery_id
                  AND (prior.order_id,prior.occurred_at,prior.amount_fen,prior.sku_id,prior.units)
                    IS DISTINCT FROM (incoming.order_id,incoming.occurred_at,
                        incoming.amount_fen,incoming.sku_id,incoming.units)
                LIMIT 1
            """, (delivery_id,)).fetchone()
            if conflict is not None:
                raise QualityError("manifest.json", 0, "event revision conflict")
        return ()
    except QualityError as error:
        with conn.transaction():
            scope(conn, tenant)
            conn.execute("""
                INSERT INTO tw.delivery_error
                    (tenant_id,manifest_digest,filename,row_number,reason)
                VALUES (tw.current_tenant(),%s,%s,%s,%s)
            """, (digest, error.file, error.row, error.reason))
        raise
