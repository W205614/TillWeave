"""Consume tenant-scoped, digest-bound CSV uploads."""
import hashlib
from datetime import datetime

from psycopg.types.json import Jsonb

from worker.accounting import post
from worker.delivery import save, scope
from worker.jobs import Lease, LeaseLost
from worker.metrics import Window
from worker.publication import calculate, publish_locked, StaleInput
from worker.quality import QualityError, validate


def claim(conn):
    with conn.transaction():
        row = conn.execute("SELECT * FROM tw.claim_upload()").fetchone()
        return Lease(*row) if row else None


def authorize(conn, lease):
    scope(conn, lease.tenant)
    request = conn.execute("""
        SELECT s.code,tw.may_process(u.requested_by,u.store_id,'import'),u.digest,u.created_at
        FROM tw.upload u JOIN tw.store s USING(tenant_id,store_id)
        WHERE u.upload_id=%s AND u.state='running' AND u.attempt_id=%s
          AND u.lease_until>clock_timestamp()
    """, (lease.job, lease.attempt)).fetchone()
    if not request:
        raise LeaseLost()
    if not request[1]:
        raise PermissionError("import permission revoked")
    return request[0], request[2], request[3]


def finish(conn, lease, state, outcome):
    scope(conn, lease.tenant)
    if not conn.execute("""
        UPDATE tw.upload SET state=%s,lease_until=NULL,result=%s
        WHERE upload_id=%s AND state='running' AND attempt_id=%s AND lease_until>clock_timestamp()
        RETURNING upload_id
    """, (state, Jsonb(outcome), lease.job, lease.attempt)).fetchone():
        raise LeaseLost()
    conn.execute("UPDATE tw.upload_file SET content=NULL WHERE upload_id=%s", (lease.job,))


def read(conn, lease):
    with conn.transaction():
        shop, digest, accepted_at = authorize(conn, lease)
        rows = conn.execute("""
            SELECT filename,content,digest FROM tw.upload_file WHERE upload_id=%s
        """, (lease.job,)).fetchall()
    files = {}
    checksum = hashlib.sha256()
    for name, content, expected in sorted(rows):
        actual = hashlib.sha256(content).hexdigest()
        if actual != expected:
            raise QualityError(name, 0, "digest mismatch")
        checksum.update(f"{name}:{actual}\n".encode())
        files[name] = content
    if "manifest.json" not in files or checksum.hexdigest() != digest:
        raise QualityError("manifest.json", 0, "digest mismatch")
    return validate(files.pop("manifest.json"), files, {shop}), accepted_at


def datasets(data, receipt, accepted_at):
    received = receipt.received
    deadline = datetime.fromisoformat(data["deadline"])
    result = {}
    for part in data["files"]:
        name = part["file"]
        kind = name.split("-")[0]
        item = result.setdefault(kind, {"received": 0, "expected": 0, "rows": 0,
                                        "missing": [], "late": False})
        item["expected"] += 1
        if name not in received:
            item["missing"].append(name)
            item["late"] |= accepted_at > deadline
            continue
        item["received"] += 1
        item["rows"] += part["rows"]
        item["late"] |= received[name] > deadline
        # Controls are verified per shard. Never expose a second total for posted facts.
        if receipt.missing and part["amount_fen"] is not None:
            item["checkedFen"] = item.get("checkedFen", 0) + part["amount_fen"]
    for item in result.values():
        if "checkedFen" in item:
            item["checkedFen"] = str(item["checkedFen"])
    return result


def process(conn, lease):
    batch, accepted_at = read(conn, lease)
    data = batch.manifest
    if accepted_at < datetime.fromisoformat(data["end"]):
        raise QualityError("manifest.json", 0, "window not ended")
    store = data["store"]
    with conn.transaction():
        authorize(conn, lease)
        receipt = save(conn, batch, accepted_at)
        if not receipt.missing:
            post(conn, lease.tenant, {store}, receipt.delivery_id)
        summary = datasets(data, receipt, accepted_at)
        # Do not commit an expired attempt's staged facts.
        previous = conn.execute("""
            SELECT m.source,m.starts_at,m.ends_at
            FROM tw.latest_metric m JOIN tw.store s USING(tenant_id,store_id)
            WHERE s.code=%s AND m.stale
        """, (store,)).fetchall()
        authorize(conn, lease)
    current = Window(store, data["source"], datetime.fromisoformat(data["start"]),
                     datetime.fromisoformat(data["end"]))
    # An original payment or a correction can also affect earlier refunds and comparisons.
    windows = {Window(store, *row) for row in previous} | {current}
    candidates = calculate(conn, lease.tenant, windows)
    with conn.transaction():
        authorize(conn, lease)
        versions = publish_locked(conn, lease.tenant, candidates)
        state = "waiting" if receipt.missing else "succeeded"
        outcome = {"batch": data["batch"], "revision": data["revision"],
                   "store": store, "source": data["source"], "start": data["start"], "end": data["end"],
                   "delivery": str(receipt.delivery_id), "version": str(versions[current]),
                   "deadline": data["deadline"], "datasets": summary,
                   "missing": list(receipt.missing), "late": receipt.late}
        finish(conn, lease, state, outcome)
    return state


def execute(conn, lease):
    try:
        return process(conn, lease)
    except LeaseLost:
        raise
    except QualityError as error:
        failure = {"file": error.file, "row": error.row, "reason": error.reason}
        if error.deadline:
            failure["deadline"] = error.deadline
        with conn.transaction():
            finish(conn, lease, "rejected", failure)
        return "rejected"
    except (PermissionError, LookupError, StaleInput):
        with conn.transaction():
            finish(conn, lease, "failed", {"reason": "authorization or input changed"})
        return "failed"
    except Exception:
        with conn.transaction():
            finish(conn, lease, "failed", {"reason": "processing failure"})
        raise
