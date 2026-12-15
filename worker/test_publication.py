import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from pathlib import Path
from threading import Barrier

import psycopg

from demo.generate import delivery, generate
from worker.declines import conclusion
from worker.accounting import post
from worker.backfill import backfill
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

    def test_enterprise_rule_at_window_start(self):
        with psycopg.connect(user="tw_api") as api:
            scope(api, SECOND)
            api.execute("""
                INSERT INTO tw.decline_rule(tenant_id,effective_on,drop_bps,min_orders) VALUES
                  (tw.current_tenant(),'2026-12-08',3000,100),
                  (tw.current_tenant(),'2026-12-09',3500,100)
            """)
        delivery(self.root / "rules", "A", -7, 100)
        delivery(self.root / "rules", "A", 0, 70)
        windows = []
        for day in ("01", "08"):
            raw, files = load(self.root / f"rules/A-2026-12-{day}")
            data = dict(json.loads(raw), source="threshold")
            receipt = receive(self.conn, SECOND, {"A"}, json.dumps(data).encode(), files)
            post(self.conn, SECOND, {"A"}, receipt.delivery_id)
            windows.append(Window("A", data["source"], datetime.fromisoformat(data["start"]),
                                  datetime.fromisoformat(data["end"])))
        publish(self.conn, SECOND, calculate(self.conn, SECOND, windows))
        sql = "SELECT effective_on::text,conclusion FROM tw.latest_decline WHERE source='threshold'"
        self.assertEqual(self.query(sql, (), SECOND), [("2026-12-08", "active")])
        self.assertEqual(self.query(sql, (), FIRST), [])

    def test_source_assignment_and_inventory_evidence(self):
        source = "ledger"
        self.ingest("A", source)
        w = dinner("A", source)
        before = publish(self.conn, FIRST, calculate(self.conn, FIRST, [w]))[w]
        with psycopg.connect(user="tw_migrate") as admin:
            actor, = admin.execute("""
                INSERT INTO tw.account(login,password_hash) VALUES ('sources','disabled') RETURNING account_id
            """).fetchone()
            admin.execute("INSERT INTO tw.member(tenant_id,account_id,role) VALUES (%s,%s,'ADMIN')", (FIRST,actor))
            # Only the synthetic fixture dates the configuration to before acceptance.
            admin.execute("""
                INSERT INTO tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id,created_at)
                SELECT tenant_id,store_id,1,'2026-12-01',%s,'CHANGES',%s,'2026-11-30 12:00+08'
                FROM tw.store WHERE tenant_id=%s AND code='A'
            """, (source,actor,FIRST))
            admin.execute("""
                INSERT INTO tw.primary_source(tenant_id,store_id,version,effective_date,source,inventory,actor_id,created_at)
                SELECT tenant_id,store_id,1,'2026-12-01',%s,
                    CASE code WHEN 'C' THEN 'SNAPSHOT' ELSE 'CHANGES' END,%s,
                    CASE code WHEN 'C' THEN '2026-11-30 12:00+08' ELSE '2026-12-09 12:00+08' END::timestamptz
                FROM tw.store WHERE tenant_id=%s AND code IN ('B','C')
            """, (source,actor,FIRST))
        version = publish(self.conn, FIRST, calculate(self.conn, FIRST, [w]))[w]
        status = """
            SELECT primary_version,tw.has_change_series(version_id,'RICE'),tw.has_change_series(version_id,'OTHER')
            FROM tw.metric_version WHERE version_id=%s
        """
        self.assertEqual(self.query(status, (before,)), [(None,False,False)])
        self.assertEqual(self.query(status, (version,)), [(1,True,False)])
        self.assertEqual(self.query(status, (version,), SECOND), [])
        # Identical rows from a retroactive assignment or a snapshot source stay point observations.
        for shop in ("B","C"):
            raw, files = load(self.root / "first/A-2026-12-08")
            manifest = dict(json.loads(raw), store=shop, source=source)
            incoming = receive(self.conn,FIRST,{shop},json.dumps(manifest).encode(),files)
            post(self.conn,FIRST,{shop},incoming.delivery_id)
            slot = dinner(shop,source)
            snapshot = publish(self.conn,FIRST,calculate(self.conn,FIRST,[slot]))[slot]
            self.assertEqual(self.query(status,(snapshot,)), [(1,False,False)])
        # A new overlapping batch introduces inventory not attested by this exact window.
        raw, files = load(self.root / "first/A-2026-12-08")
        extra = dict(json.loads(raw), source=source, batch="other-range",
                     start="2026-12-08T17:00:00+08:00")
        extra["files"] = [f for f in extra["files"] if f["file"].startswith("inventory-")]
        part = files["inventory-1.csv"].replace(b"18:00:00",b"18:05:00")
        receipt = receive(self.conn,FIRST,{"A"},json.dumps(extra).encode(),{"inventory-1.csv":part})
        post(self.conn,FIRST,{"A"},receipt.delivery_id)
        changed = publish(self.conn, FIRST, calculate(self.conn, FIRST, [w]))[w]
        self.assertEqual(self.query(status, (changed,)), [(1,False,False)])
        self.assertEqual(self.query(status, (version,)), [(1,True,False)])

    def test_decline_boundaries(self):
        base = {"orders": 30, "net_fen": 100000, "exclusions": []}
        current = {"net_fen": 80000, "exclusions": []}
        self.assertEqual(conclusion(current, base, 2000, 30), "active")
        self.assertEqual(conclusion(dict(current, net_fen=80001), base, 2000, 30), "withdrawn")
        self.assertEqual(conclusion(dict(current, net_fen=0), base, 2000, 30), "active")
        self.assertEqual(conclusion(current, dict(base, orders=29), 2000, 30), "withdrawn")
        self.assertEqual(conclusion(current, dict(base, net_fen=0), 2000, 30), "withdrawn")
        self.assertEqual(conclusion(current, dict(base, exclusions=["outside_hours"]), 2000, 30),
                         "pending")

    def test_decline_concurrency_and_correction(self):
        windows = []
        source = "decline"
        for offset, count in [(-7, 100), (0, 70)]:
            delivery(self.root / source, "A", offset, count)
            day = "01" if offset == -7 else "08"
            raw, files = load(self.root / source / f"A-2026-12-{day}")
            data = dict(json.loads(raw), source=source)
            receipt = receive(self.conn, FIRST, {"A"}, json.dumps(data).encode(), files)
            post(self.conn, FIRST, {"A"}, receipt.delivery_id)
            windows.append(Window("A", source, datetime.fromisoformat(data["start"]),
                                  datetime.fromisoformat(data["end"])))
        gate = Barrier(2, timeout=10)

        def run(window):
            with psycopg.connect(autocommit=True) as conn:
                candidates = calculate(conn, FIRST, [window])
                gate.wait()
                return publish(conn, FIRST, candidates)[window]

        with ThreadPoolExecutor(max_workers=2) as pool:
            base, current = pool.map(run, windows)
        sql = """
            SELECT revision,conclusion,current_id,baseline_id FROM tw.decline
            JOIN tw.decline_evidence USING(tenant_id,alert_id) WHERE source=%s ORDER BY revision
        """
        initial = [(1, "active", current, base)]
        self.assertEqual(self.query(sql, (source,)), initial)
        self.assertGreaterEqual(backfill(self.conn, FIRST, "A"), 2)
        with self.assertRaises(LookupError):
            backfill(self.conn, SECOND, "B")
        publish(self.conn, FIRST, calculate(self.conn, FIRST, windows))
        self.assertEqual(self.query(sql, (source,)), initial)
        self.assertEqual(self.query(sql, (source,), SECOND), [])
        with self.assertRaises(psycopg.errors.InsufficientPrivilege):
            self.query("DELETE FROM tw.decline_evidence", ())
        raw, files = load(self.root / "correction/A-2026-12-08")
        manifest = json.dumps(dict(json.loads(raw), source=source)).encode()
        receipt = receive(self.conn, FIRST, {"A"}, manifest, files)
        post(self.conn, FIRST, {"A"}, receipt.delivery_id)
        latest = "SELECT conclusion FROM tw.latest_decline WHERE source=%s"
        self.assertEqual(self.query(latest, (source,)), [("pending",)])
        updated = publish(self.conn, FIRST, calculate(self.conn, FIRST, windows[1:]))
        self.assertEqual(self.query(sql, (source,)), initial)
        previous = publish(self.conn, FIRST, calculate(self.conn, FIRST, windows[:1]))
        self.assertEqual(self.query(sql, (source,)), initial + [
            (2, "withdrawn", updated[windows[1]], previous[windows[0]])])
        self.assertEqual(self.query(latest, (source,)), [("withdrawn",)])

    def test_partial_and_complete_b_never_alert(self):
        source = "gap"
        window = dinner("B", source)
        prior = Window("B", source, window.start - timedelta(days=7), window.end - timedelta(days=7))
        raw, files = load(self.root / "first/B-2026-12-01")
        manifest = json.dumps(dict(json.loads(raw), source=source)).encode()
        receipt = receive(self.conn, FIRST, {"B"}, manifest, files)
        post(self.conn, FIRST, {"B"}, receipt.delivery_id)
        for partial in [True, False]:
            self.ingest("B", source, partial)
            publish(self.conn, FIRST, calculate(self.conn, FIRST, [prior, window]))
            self.assertEqual(self.query("SELECT alert_id FROM tw.decline WHERE source=%s",
                                        (source,)), [])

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
