"""Publish synthetic batches in a pre-provisioned isolated browser test cluster."""
import json
import sys
import tempfile
from datetime import datetime
from pathlib import Path
from uuid import UUID

import psycopg

from demo.generate import delivery, generate
from worker.accounting import post
from worker.delivery import receive
from worker.metrics import Window
from worker.publication import calculate, publish


def load(conn, root, tenant, stores, source=None, *, continuous_inventory=False):
    windows = []
    for path in sorted(root.glob("*/manifest.json")):
        raw = path.read_bytes()
        data = json.loads(raw)
        if source:
            data["source"] = source
            raw = json.dumps(data).encode()
        rows = {p.name: p.read_bytes() for p in path.parent.glob("*.csv")}
        receipt = receive(conn, tenant, stores, raw, rows, continuous_inventory=continuous_inventory)
        post(conn, tenant, stores, receipt.delivery_id)
        windows.append(Window(data["store"], data["source"], datetime.fromisoformat(data["start"]),
                              datetime.fromisoformat(data["end"])))
    return windows


def inquiry_windows(conn, root, tenant):
    # Opposite changes under the same SKU, equal refund amounts on different sale dates.
    folder = root / "focus"
    delivery(folder, "A", -7, 5, (4, 0, 0), unit=10000, returns=1)
    delivery(folder, "A", -1, 1, unit=10000)
    delivery(folder, "A", 0, 5, (2, 0, 0), unit=10000, cross_day=True)
    delivery(folder, "B", -7, 5, (2, 0, 0), unit=10000)
    delivery(folder, "B", 0, 5, (4, 0, 0), unit=10000)
    return load(conn, folder, tenant, {"A", "B"}, "focus")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp, psycopg.connect(autocommit=True) as conn:
        root = Path(tmp) / "data"
        generate(root, sys.argv[1])
        first = UUID("a0000000-0000-0000-0000-000000000001")
        second = UUID("b0000000-0000-0000-0000-000000000002")
        # Recovery tests seed an older schema with no inventory provenance.
        evidence, = conn.execute("SELECT to_regclass('tw.continuous_inventory') IS NOT NULL").fetchone()
        windows = load(conn, root / "first", first, {"A", "B", "C"}, continuous_inventory=evidence)
        windows += load(conn, root / "refund", first, {"A"}, "refund")
        windows += load(conn, root / "correction", first, {"A"}, "correction")
        if "--inquiry" in sys.argv:
            windows += inquiry_windows(conn, root, first)
        if "--notices" in sys.argv:
            # The demo dinner can still be in progress on D+7. Exercise reminders on a completed lunch.
            lunch = root / "lunch"
            delivery(lunch, "A", -7, 100, start_hour=12)
            delivery(lunch, "A", 0, 60, start_hour=12)
            if sys.argv[1] in ("next", "review"):
                delivery(lunch, "A", 1, 80, start_hour=12)
            if sys.argv[1] == "review":
                delivery(lunch, "A", 7, 95, start_hour=12)
            windows += load(conn, lunch, first, {"A"}, "lunch")
        publish(conn, first, calculate(conn, first, windows))
        windows = load(conn, root / "second", second, {"A"}, continuous_inventory=evidence)
        publish(conn, second, calculate(conn, second, windows))
