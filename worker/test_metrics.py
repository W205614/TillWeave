import json
import tempfile
import unittest
from datetime import datetime
from pathlib import Path

import psycopg

from demo.generate import generate
from worker.accounting import post
from worker.delivery import receive, scope
from worker.metrics import Window, sales
from worker.test_delivery import FIRST, load


class Metrics(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name) / "metrics"
        generate(cls.root, "complete")

    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def measure(self, manifest, files):
        store = manifest["store"]
        raw = json.dumps(manifest).encode()
        receipt = receive(self.conn, FIRST, {store}, raw, files)
        post(self.conn, FIRST, {store}, receipt.delivery_id)
        window = Window(store, manifest["source"], datetime.fromisoformat(manifest["start"]),
                        datetime.fromisoformat(manifest["end"]))
        with self.conn.transaction():
            scope(self.conn, FIRST)
            store_id, = self.conn.execute("SELECT store_id FROM tw.store WHERE code=%s", (store,)).fetchone()
            return sales(self.conn, store_id, window)

    def inputs(self, name, source):
        raw, files = load(self.root / "first" / name)
        return {**json.loads(raw), "source": source}, files

    def test_controls(self):
        self.measure(*self.inputs("A-2026-12-07", "metrics"))
        base = self.measure(*self.inputs("A-2026-12-01", "metrics"))
        today = self.measure(*self.inputs("A-2026-12-08", "metrics"))
        for result, net, count, quantity in [(base,196000,100,30), (today,126000,70,6)]:
            self.assertEqual(result["exclusions"], [])
            self.assertEqual(result["net_fen"], net)
            self.assertEqual(len(result["net_10m"]), 12)
            self.assertEqual(sum(result["net_10m"]), net)
            self.assertEqual(result["orders"], count)
            self.assertEqual(result["products"]["RICE"]["units"], quantity)
            self.assertEqual(sum(p["paid_fen"] for p in result["products"].values()), result["paid_fen"])
        manifest, files = self.inputs("B-2026-12-08", "metrics")
        partial = self.measure(manifest, {k:v for k,v in files.items() if "-2." not in k})
        self.assertEqual(partial["sources"]["payment"], {"received": 1, "expected": 2, "posted": False})
        self.assertIsNone(partial["net_fen"])
        self.assertIsNone(partial["net_10m"])
        self.assertEqual(partial["exclusions"], ["incomplete"])
        complete = self.measure(manifest, files)
        self.assertEqual(complete["net_fen"], 180000)
        self.assertEqual(complete["refund_fen"], 0)

    def test_unconfirmed_refund_and_zero(self):
        result = self.measure(*self.inputs("A-2026-12-08", "without_original"))
        self.assertEqual(result["refund_fen"], 14000)
        self.assertEqual(result["exclusions"], ["unreconciled_refund"])
        manifest, files = self.inputs("C-2026-12-08", "zero")
        for part in manifest["files"]:
            name = part["file"]
            if part["amount_fen"] is not None:
                files[name] = files[name].splitlines(keepends=True)[0]
                part.update(rows=0, amount_fen=0)
        zero = self.measure(manifest, files)
        self.assertEqual(zero["orders"], 0)
        self.assertEqual(zero["net_fen"], 0)
        self.assertEqual(zero["net_10m"], [0] * 12)
        self.assertEqual(zero["exclusions"], [])

    def test_split_across_windows(self):
        manifest, files = self.inputs("C-2026-12-08", "across")
        files["payment-1.csv"] = (b"order_id,payment_id,paid_at,amount_fen\n"
                                  b"order,p1,2026-12-08T18:00:00+08:00,800\n")
        files["line-1.csv"] = (b"order_id,line_id,sku,quantity,amount_fen\n"
                               b"order,l1,RICE,1,2000\n")
        manifest["files"][0].update(rows=1, amount_fen=800)
        manifest["files"][1].update(rows=1, amount_fen=2000)
        later = {**manifest, "batch":"later", "start":"2026-12-08T20:00:00+08:00",
                 "end":"2026-12-08T22:00:00+08:00", "deadline":"2026-12-08T22:15:00+08:00",
                 "files":[{**manifest["files"][0], "amount_fen":1200}, *manifest["files"][1:3]]}
        self.measure(manifest, files)
        second = self.measure(later, {"payment-1.csv": files["payment-1.csv"].replace(
            b"p1",b"p2").replace(b"18:", b"20:").replace(b"800", b"1200"),
            "line-1.csv": files["line-1.csv"], "refund-1.csv":files["refund-1.csv"]})
        first = self.measure(manifest, files)
        for result, amount in [(first,800), (second,1200)]:
            self.assertEqual(result["net_fen"], amount)
            self.assertEqual(result["orders"], 1)
            self.assertEqual(result["products"], {})
            self.assertEqual(result["pending"], [{"order":"order", "window_fen":amount,
                                                  "order_fen":2000, "reason":"split_payment"}])
