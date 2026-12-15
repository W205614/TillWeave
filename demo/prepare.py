"""Publish synthetic batches in a pre-provisioned isolated browser test cluster."""
import json
import sys
import tempfile
from datetime import datetime
from pathlib import Path
from uuid import UUID

import psycopg

from demo.generate import generate
from worker.accounting import post
from worker.delivery import receive
from worker.metrics import Window
from worker.publication import calculate, publish


def load(conn, root, tenant, stores, source=None):
    windows = []
    for path in sorted(root.glob("*/manifest.json")):
        raw = path.read_bytes()
        data = json.loads(raw)
        if source:
            data["source"] = source
            raw = json.dumps(data).encode()
        rows = {p.name: p.read_bytes() for p in path.parent.glob("*.csv")}
        receipt = receive(conn, tenant, stores, raw, rows)
        post(conn, tenant, stores, receipt.delivery_id)
        windows.append(Window(data["store"], data["source"], datetime.fromisoformat(data["start"]),
                              datetime.fromisoformat(data["end"])))
    return windows


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, psycopg.connect(autocommit=True) as conn:
        root = Path(tmp) / "data"
        generate(root, sys.argv[1])
        first = UUID("a0000000-0000-0000-0000-000000000001")
        second = UUID("b0000000-0000-0000-0000-000000000002")
        windows = load(conn, root / "first", first, {"A", "B", "C"})
        windows += load(conn, root / "refund", first, {"A"}, "refund")
        windows += load(conn, root / "correction", first, {"A"}, "correction")
        publish(conn, first, calculate(conn, first, windows))
        windows = load(conn, root / "second", second, {"A"})
        publish(conn, second, calculate(conn, second, windows))
