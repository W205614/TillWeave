import json
import tempfile
import unittest
from pathlib import Path

import psycopg

from demo.generate import generate
from worker.accounting import post
from worker.delivery import receive, scope
from worker.quality import QualityError
from worker.test_delivery import FIRST, SECOND, load


class Accounting(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name) / "demo"
        generate(cls.root, "complete")

    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def query(self, sql, tenant=FIRST):
        with self.conn.transaction():
            scope(self.conn, tenant)
            return self.conn.execute(sql).fetchone()

    def import_day(self, path, tenant=FIRST):
        receipt = receive(self.conn, tenant, {"A"}, *load(self.root / path))
        self.assertEqual(post(self.conn, tenant, {"A"}, receipt.delivery_id), ())
        return receipt.delivery_id

    def test_accounts(self):
        today = self.import_day("first/A-2026-12-08")
        check = """SELECT paid,allocated,refunded FROM tw.order_balance
                   WHERE source='demo' AND order_id='A-2026-12-07-1'"""
        self.assertEqual(self.query(check), (None, None, 10000))
        self.import_day("first/A-2026-12-07")
        self.assertEqual(self.query(check), (10000, 10000, 10000))
        self.import_day("first/A-2026-12-01")
        self.import_day("first/A-2026-12-08")
        self.import_day("second/A-2026-12-08", SECOND)
        with self.assertRaises(LookupError):
            post(self.conn, SECOND, {"A"}, today)
        with self.assertRaises(LookupError):
            post(self.conn, FIRST, {"B"}, today)
        control = """
            SELECT sum(amount_fen) FILTER (WHERE kind='payment'),
                   count(DISTINCT order_id) FILTER (WHERE kind='payment'),
                   sum(amount_fen) FILTER (WHERE kind='refund'),
                   count(*) FILTER (WHERE kind='inventory')
            FROM tw.current_fact WHERE source='demo'
              AND occurred_at >= '2026-12-08 18:00+08' AND occurred_at < '2026-12-08 20:00+08'
        """
        self.assertEqual(self.query(control), (140000, 70, 14000, 3))
        self.assertEqual(self.query(control, SECOND), (14000, 4, None, 1))
        self.assertEqual(self.query(control.replace("12-08", "12-01")), (200000, 100, 4000, 1))

    def test_revisions(self):
        raw, files = load(self.root / "first/C-2026-12-08")
        data = json.loads(raw)
        data["source"] = "replay"

        def attempt(batch, revision):
            data.update(batch=batch, revision=revision)
            return receive(self.conn, FIRST, {"C"}, json.dumps(data).encode(), files).delivery_id

        for name in ("one", "two"):
            post(self.conn, FIRST, {"C"}, attempt(name, 1))
        balance = """SELECT sum(paid), sum(allocated) FROM tw.order_balance WHERE source='replay'"""
        self.assertEqual(self.query(balance), (6000, 6000))
        files["payment-1.csv"] = files["payment-1.csv"].replace(b"2000", b"3000", 1)
        data["files"][0]["amount_fen"] = 7000
        with self.assertRaisesRegex(QualityError, "event revision conflict"):
            post(self.conn, FIRST, {"C"}, attempt("changed", 1))
        self.assertEqual(self.query(balance), (6000, 6000))
        post(self.conn, FIRST, {"C"}, attempt("changed", 2))
        self.assertEqual(self.query(balance), (7000, 6000))
        files["payment-1.csv"] = files["payment-1.csv"].replace(b"3000", b"2000", 1)
        data["files"][0]["amount_fen"] = 6000
        post(self.conn, FIRST, {"C"}, attempt("late", 1))
        self.assertEqual(self.query(balance), (7000, 6000))

    def test_multiple_payments_and_refunds(self):
        raw, files = load(self.root / "first/C-2026-12-08")
        data = json.loads(raw)
        data["source"] = "split"
        files["payment-1.csv"] = (
            b"order_id,payment_id,paid_at,amount_fen\n"
            b"X,p1,2026-12-08T18:00:00+08:00,1999\n"
            b"X,p2,2026-12-08T18:01:00+08:00,1\n"
            b"X,p2,2026-12-08T18:01:00+08:00,1\n")
        files["line-1.csv"] = (b"order_id,line_id,sku,quantity,amount_fen\n"
                               b"X,1,RICE,1,1000\nX,2,OTHER,1,1000\n")
        files["refund-1.csv"] = (b"order_id,refund_id,refunded_at,amount_fen\n"
                                 b"X,r1,2026-12-08T18:02:00+08:00,600\n"
                                 b"X,r2,2026-12-08T18:05:00+08:00,1400\n")
        data["files"][0].update(rows=3, amount_fen=2001)
        data["files"][1].update(rows=2, amount_fen=2000)
        data["files"][2].update(rows=2, amount_fen=2000)
        for revision, status in [(1, "balanced"), (2, "excess_refund")]:
            data["revision"] = revision
            receipt = receive(self.conn, FIRST, {"C"}, json.dumps(data).encode(), files)
            post(self.conn, FIRST, {"C"}, receipt.delivery_id)
            self.assertEqual(self.query("""
                SELECT paid,allocated,refunded,refund_status,line_status
                FROM tw.order_balance WHERE source='split'
            """), (2000, 2000, 1999+revision, status, "balanced"))
            files["refund-1.csv"] = files["refund-1.csv"].replace(b"1400", b"1401")
            data["files"][2]["amount_fen"] = 2001

    def test_partial(self):
        raw, files = load(self.root / "first/B-2026-12-08")
        raw = raw.replace(b'"demo"', b'"partial"')
        del files["payment-2.csv"]
        receipt = receive(self.conn, FIRST, {"B"}, raw, files)
        self.assertEqual(post(self.conn, FIRST, {"B"}, receipt.delivery_id), ("payment-2.csv",))
        self.assertEqual(self.query("SELECT count(*) FROM tw.current_fact WHERE source='partial'"), (0,))
