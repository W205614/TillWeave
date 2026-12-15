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
