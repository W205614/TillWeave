import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
from uuid import UUID

import psycopg

from demo.generate import generate
from worker.delivery import receive, scope
from worker.quality import QualityError

FIRST = UUID("a0000000-0000-0000-0000-000000000001")
SECOND = UUID("b0000000-0000-0000-0000-000000000002")


def load(directory):
    return ((directory / "manifest.json").read_bytes(),
            {f.name: f.read_bytes() for f in directory.glob("*.csv")})


class Storage(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name) / "data"
        generate(cls.root, "complete")

    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def count(self, tenant, table):
        with self.conn.transaction():
            scope(self.conn, tenant)
            return self.conn.execute(psycopg.sql.SQL("SELECT count(*) FROM tw.{}")
                                     .format(psycopg.sql.Identifier(table))).fetchone()[0]

    def test_only_new_trusted_inventory_is_certified(self):
        raw, files = load(self.root / "first/A-2026-12-08")
        ordinary = raw.replace(b'"demo"', b'"ordinary"')
        receive(self.conn, FIRST, {"A"}, ordinary, files)
        receive(self.conn, FIRST, {"A"}, ordinary, files, continuous_inventory=True)
        incomplete = {name: content for name, content in files.items() if name != "inventory-1.csv"}
        receive(self.conn, FIRST, {"A"}, raw.replace(b'"demo"', b'"incomplete"'), incomplete,
                continuous_inventory=True)
        self.assertEqual(self.count(FIRST, "continuous_inventory"), 0)
        fixture = raw.replace(b'"demo"', b'"fixture"')
        receipt = receive(self.conn, FIRST, {"A"}, fixture, files, continuous_inventory=True)
        receive(self.conn, FIRST, {"A"}, fixture, files)
        self.assertEqual(self.count(FIRST, "continuous_inventory"), 1)
        self.assertEqual(self.count(SECOND, "continuous_inventory"), 0)
        with self.assertRaises(psycopg.errors.ForeignKeyViolation), self.conn.transaction():
            scope(self.conn, SECOND)
            self.conn.execute("INSERT INTO tw.continuous_inventory VALUES (%s,%s)", (SECOND,receipt.delivery_id))
        with self.assertRaises(psycopg.errors.InsufficientPrivilege), psycopg.connect(user="tw_api") as db:
            scope(db, FIRST)
            db.execute("INSERT INTO tw.continuous_inventory VALUES (%s,%s)", (FIRST,receipt.delivery_id))

    def test_partial_and_concurrent_replay(self):
        manifest, files = load(self.root / "first/B-2026-12-08")
        supplement = {name: files.pop(name) for name in ("payment-2.csv", "line-2.csv")}
        receipt = receive(self.conn, FIRST, {"B"}, manifest, files)
        self.assertEqual(receipt.missing, ("payment-2.csv", "line-2.csv"))
        conflict = {**supplement, "line-1.csv": files["line-1.csv"].replace(b"OTHER", b"RICE")}
        with self.assertRaisesRegex(QualityError, "content conflict"):
            receive(self.conn, FIRST, {"B"}, manifest, conflict)
        self.assertEqual(receive(self.conn, FIRST, {"B"}, manifest, {}), receipt)
        gate = Barrier(2, timeout=10)

        def send():
            with psycopg.connect(autocommit=True) as conn:
                gate.wait()
                return receive(conn, FIRST, {"B"}, manifest, supplement)

        with ThreadPoolExecutor(max_workers=2) as pool:
            one, two = list(pool.map(lambda _: send(), range(2)))
        self.assertEqual(one, two)
        self.assertEqual(one.delivery_id, receipt.delivery_id)
        self.assertEqual(one.missing, ())
        self.assertEqual(receive(self.conn, FIRST, {"B"}, manifest, files), one)
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertEqual(self.conn.execute(
                "SELECT count(*) FROM tw.delivery_part WHERE delivery_id=%s",
                (one.delivery_id,)).fetchone()[0], 6)

    def test_conflict_and_isolation(self):
        manifest, files = load(self.root / "first/A-2026-12-08")
        first = receive(self.conn, FIRST, {"A"}, manifest, files)
        second = receive(self.conn, SECOND, {"A"}, *load(self.root / "second/A-2026-12-08"))
        self.assertNotEqual(first.delivery_id, second.delivery_id)
        self.assertEqual(self.count(SECOND, "delivery_part"), 4)
        with self.conn.transaction():
            scope(self.conn, SECOND)
            self.assertEqual(self.conn.execute(
                "SELECT content FROM tw.delivery_part WHERE delivery_id=%s",
                (first.delivery_id,)).fetchall(), [])
        before = self.count(FIRST, "delivery_error")
        other_before = self.count(SECOND, "delivery_error")
        with self.assertRaisesRegex(QualityError, "revision conflict"):
            receive(self.conn, FIRST, {"A"}, manifest.replace(b"20:15", b"20:16"), files)
        with self.assertRaisesRegex(QualityError, "content conflict"):
            receive(self.conn, FIRST, {"A"}, manifest,
                    {"line-1.csv": files["line-1.csv"].replace(b"RICE", b"OTHER")})
        self.assertEqual(self.count(FIRST, "delivery_error"), before+2)
        self.assertEqual(self.count(SECOND, "delivery_error"), other_before)
        self.assertEqual(receive(self.conn, FIRST, {"A"}, manifest, files), first)
        self.assertIsNone(self.conn.execute("SELECT tw.current_tenant()").fetchone()[0])

    def test_bad_then_good_and_late(self):
        manifest, files = load(self.root / "first/C-2026-12-08")
        data = json.loads(manifest)
        for key in ("start", "end", "deadline", "batch"):
            data[key] = data[key].replace("2026", "2000")
        raw = json.dumps(data).encode()
        before = self.count(FIRST, "delivery")
        with self.assertRaisesRegex(QualityError, "outside window"):
            receive(self.conn, FIRST, {"C"}, raw, files)
        with self.assertRaisesRegex(QualityError, "inactive or unknown"):
            receive(self.conn, SECOND, {"C"}, manifest, files)
        self.assertEqual(self.count(FIRST, "delivery"), before)
        self.assertTrue(receive(self.conn, FIRST, {"C"}, raw, {}).late)
        self.assertFalse(receive(self.conn, FIRST, {"C"}, manifest, files).missing)

    def test_disabled_store(self):
        manifest, files = load(self.root / "first/C-2026-12-08")
        with psycopg.connect(user="tw_api", autocommit=True) as api:
            def set_active(active):
                with api.transaction():
                    scope(api, FIRST)
                    api.execute("UPDATE tw.store SET active=%s WHERE code='C'", (active,))

            set_active(False)
            try:
                with self.assertRaisesRegex(QualityError, "inactive or unknown"):
                    receive(self.conn, FIRST, {"C"}, manifest, files)
            finally:
                set_active(True)
