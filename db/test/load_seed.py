"""Deterministic receipts using the normal intake, posting and publication paths."""
from pathlib import Path
import tempfile
from uuid import UUID

import psycopg

from demo.generate import delivery
from demo.prepare import load
from worker.publication import calculate, publish

with psycopg.connect(autocommit=True) as conn:
    tenant = UUID("a0000000-0000-0000-0000-000000000001")
    for code in ["A", "B"] + [f"S{i}" for i in range(3, 11)]:
        with tempfile.TemporaryDirectory() as tmp:
            for offset in range(-97, -7):  # Sep 2 through Nov 30, before the demo calendar
                delivery(Path(tmp), code, offset, 100, (10, 14, 6))
            windows = load(conn, Path(tmp), tenant, {code}, "load")
            publish(conn, tenant, calculate(conn, tenant, windows))
        print("Published", code, flush=True)
