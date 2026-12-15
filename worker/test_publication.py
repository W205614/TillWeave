import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from threading import Barrier

import psycopg

from demo.generate import generate
from worker.accounting import post
from worker.delivery import receive, scope
from worker.metrics import Window
from worker.publication import calculate, publish, StaleInput
from worker.test_delivery import FIRST, SECOND, load


def dinner(shop, source):
    return Window(shop, source, datetime.fromisoformat("2026-12-08T18:00:00+08:00"),
                  datetime.fromisoformat("2026-12-08T20:00:00+08:00"))


class Publication(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name) / "batch"
        generate(cls.root, "complete")

    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def ingest(self, shop, source, partial=False):
        raw, files = load(self.root / f"first/{shop}-2026-12-08")
        manifest = json.dumps({**json.loads(raw), "source": source}).encode()
        if partial:
            files = {k:v for k,v in files.items() if "-2." not in k}
        receipt = receive(self.conn, FIRST, {shop}, manifest, files)
        post(self.conn, FIRST, {shop}, receipt.delivery_id)

    def query(self, sql, params, tenant=FIRST):
        with psycopg.connect(user="tw_api") as api:
            scope(api, tenant)
            return api.execute(sql, params).fetchall()

    def test_event_revisions(self):
        window = dinner("C", "history")
        self.ingest("C", window.source)
        old = publish(self.conn, FIRST, calculate(self.conn, FIRST, [window]))[window]
        raw, files = load(self.root / "first/C-2026-12-08")
        data = {**json.loads(raw), "source": window.source, "revision": 2}
        data["files"][0]["amount_fen"] = 7000
        files["payment-1.csv"] = files["payment-1.csv"].replace(b"2000", b"3000", 1)
        receipt = receive(self.conn, FIRST, {"C"}, json.dumps(data).encode(), files)
        post(self.conn, FIRST, {"C"}, receipt.delivery_id)
        new = publish(self.conn, FIRST, calculate(self.conn, FIRST, [window]))[window]
        sql = """
            SELECT revision,sum(amount_fen) FROM tw.version_event
            WHERE version_id=%s AND in_window AND kind='payment' GROUP BY revision
        """
        self.assertEqual(self.query(sql, (old,)), [(1, 6000)])
        self.assertEqual(self.query(sql, (new,)), [(2, 7000)])
        self.assertEqual(self.query(sql, (new,), SECOND), [])
        with self.assertRaises(psycopg.errors.InsufficientPrivilege):
            self.query("SELECT * FROM tw.observation LIMIT 1", ())

    def test_original_payment_and_catalog(self):
        window = dinner("A", "original")
        raw, files = load(self.root / "first/A-2026-12-07")
        manifest = json.dumps({**json.loads(raw), "source": window.source}).encode()
        receipt = receive(self.conn, FIRST, {"A"}, manifest, files)
        post(self.conn, FIRST, {"A"}, receipt.delivery_id)
        self.ingest("A", window.source)
        version = publish(self.conn, FIRST, calculate(self.conn, FIRST, [window]))[window]
        sql = """
            SELECT count(*) FILTER (WHERE kind='payment' AND in_window),
                   sum(amount_fen) FILTER (WHERE kind='payment' AND NOT in_window),
                   sum(units) FILTER (WHERE kind='line' AND name='招牌饭' AND sale_at IS NOT NULL),
                   count(*) FILTER (WHERE kind='refund'),
                   count(*) FILTER (WHERE kind='inventory' AND units=0)
            FROM tw.version_event WHERE version_id=%s
        """
        self.assertEqual(self.query(sql, (version,)), [(70, 10000, 6, 3, 1)])

    def test_supplement(self):
        window = dinner("B", "supplement")
        self.ingest("B", "supplement", partial=True)
        old = calculate(self.conn, FIRST, [window])
        old_id = publish(self.conn, FIRST, old)[window]
        self.ingest("B", "supplement")
        latest = "SELECT version_id,stale FROM tw.latest_metric WHERE source=%s"
        self.assertEqual(self.query(latest, ("supplement",)), [(old_id, True)])
        new = calculate(self.conn, FIRST, [window])
        self.assertEqual(new[0].result["net_fen"], 180000)
        new_id = publish(self.conn, FIRST, new)[window]
        with self.assertRaises(StaleInput):
            publish(self.conn, FIRST, old)
        self.assertEqual(self.query(latest, ("supplement",)), [(new_id, False)])
        self.assertEqual(self.query(latest, ("supplement",), SECOND), [])
        self.assertEqual(self.query("SELECT result FROM tw.metric_version WHERE version_id=%s",
                                    (old_id,)), [(old[0].result,)])
        with self.assertRaises(LookupError):
            publish(self.conn, SECOND, new)

    def test_concurrent_overlap(self):
        windows = [dinner(shop, "overlap") for shop in "ABC"]
        for shop in "ABC":
            self.ingest(shop, "overlap")
        gate = Barrier(2, timeout=10)

        def run(group):
            with psycopg.connect(autocommit=True) as conn:
                candidates = calculate(conn, FIRST, group)
                gate.wait()
                return publish(conn, FIRST, candidates)

        with ThreadPoolExecutor(max_workers=2) as pool:
            first, second = list(pool.map(run, [windows[:2], windows[:0:-1]]))
        self.assertEqual(first[windows[1]], second[windows[1]])
        self.assertEqual(self.query("SELECT count(*) FROM tw.metric_version WHERE source=%s",
                                    ("overlap",)), [(3,)])
        run_again = publish(self.conn, FIRST, calculate(self.conn, FIRST, windows))
        self.assertEqual(run_again, first | second)
        self.assertEqual(len(run_again), 3)

    def test_atomic_rejection(self):
        windows = [dinner(shop, "atomic") for shop in "AB"]
        candidates = calculate(self.conn, FIRST, windows)
        last = max(candidates, key=lambda c: c.store_id)
        self.ingest(last.window.store, "atomic")
        with self.assertRaises(StaleInput):
            publish(self.conn, FIRST, candidates)
        self.assertEqual(self.query("SELECT version_id FROM tw.metric_version WHERE source=%s",
                                    ("atomic",)), [])
