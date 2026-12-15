import hashlib
import tempfile
import unittest
from pathlib import Path

import psycopg

from demo.generate import generate
from worker.delivery import scope
from worker.jobs import LeaseLost
from worker.uploads import claim, execute
from worker.test_delivery import FIRST, SECOND, load


class Uploads(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.root = Path(tmp.name) / "data"
        generate(cls.root, "complete")
        with psycopg.connect(user="tw_migrate") as db:
            cls.actor, = db.execute("""
                INSERT INTO tw.account(login,password_hash) VALUES ('uploader','disabled')
                RETURNING account_id
            """).fetchone()
            cls.shop, = db.execute("""
                SELECT store_id FROM tw.store WHERE tenant_id=%s AND code='B'
            """, (FIRST,)).fetchone()
            db.execute("""
                INSERT INTO tw.member(tenant_id,account_id,role,can_import)
                VALUES (%s,%s,'DATA',true)
            """, (FIRST, cls.actor))
            db.execute("INSERT INTO tw.store_grant VALUES (%s,%s,%s)", (FIRST, cls.actor, cls.shop))

    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def enqueue(self, source, day="08", partial=False, corrupt=False, wrong=False):
        raw, parts = load(self.root / f"first/B-2026-12-{day}")
        if partial:
            parts = {k:v for k,v in parts.items() if "-2" not in k}
        if corrupt:
            parts["payment-1.csv"] = parts["payment-1.csv"].replace(b"2000", b"oops", 1)
        if wrong:
            raw = raw.replace(b'"B"',b'"A"')
        parts["manifest.json"] = raw.replace(b'"demo"',f'"{source}"'.encode())
        hashes = {k:hashlib.sha256(v).hexdigest() for k,v in parts.items()}
        digest = hashlib.sha256("".join(f"{k}:{hashes[k]}\n" for k in sorted(parts)).encode()).hexdigest()
        with psycopg.connect(user="tw_api") as conn:
            scope(conn, FIRST)
            job, = conn.execute("""
                INSERT INTO tw.upload(tenant_id,store_id,requested_by,digest)
                VALUES (%s,%s,%s,%s) RETURNING upload_id
            """, (FIRST,self.shop,self.actor,digest)).fetchone()
            for name, content in parts.items():
                conn.execute("INSERT INTO tw.upload_file VALUES (%s,%s,%s,%s,%s)",
                             (FIRST,job,name,hashes[name],content))
        return job

    def result(self, job):
        with self.conn.transaction():
            scope(self.conn, SECOND)
            self.assertIsNone(self.conn.execute("SELECT state FROM tw.upload WHERE upload_id=%s",
                                                (job,)).fetchone())
            scope(self.conn, FIRST)
            self.assertIsNone(self.conn.execute("""
                SELECT FROM tw.upload_file WHERE upload_id=%s AND content IS NOT NULL
            """, (job,)).fetchone())
            return self.conn.execute("SELECT result FROM tw.upload WHERE upload_id=%s",
                                     (job,)).fetchone()[0]

    def accepted(self, source, at, **options):
        job = self.enqueue(source, **options)
        with psycopg.connect(user="tw_migrate") as db:
            db.execute("UPDATE tw.upload SET created_at=%s WHERE upload_id=%s",
                       (f"2026-12-08 {at}+08", job))
        return job

    def test_claim_during_report(self):
        job = self.enqueue("reader")
        with psycopg.connect(user="tw_api") as reader:
            scope(reader, FIRST)
            self.assertIsNotNone(reader.execute(
                "SELECT FROM tw.tenant WHERE tenant_id=%s FOR SHARE", (FIRST,)).fetchone())
            lease = claim(self.conn)
        self.assertIsNotNone(lease)
        self.assertEqual(lease.job, job)
        execute(self.conn, lease)

    def test_acceptance_time_survives_queue_and_retry(self):
        job = self.accepted("cutoff", "19:59:59.999999")
        claim(self.conn)
        with psycopg.connect(user="tw_migrate") as db:
            db.execute("UPDATE tw.upload SET lease_until=now() WHERE upload_id=%s", (job,))
        self.assertEqual(execute(self.conn, claim(self.conn)), "rejected")
        self.assertEqual(self.result(job)["reason"], "window not ended")
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertIsNone(self.conn.execute("SELECT FROM tw.delivery WHERE source='cutoff'").fetchone())
            self.assertIsNone(self.conn.execute("SELECT FROM tw.latest_metric WHERE source='cutoff'").fetchone())

        retry = self.accepted("cutoff", "20:00:00")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        self.assertFalse(self.result(retry)["late"])

    def test_supplement_uses_first_receipt_of_each_part(self):
        first = self.accepted("timely", "20:01:00", partial=True)
        self.assertEqual(execute(self.conn, claim(self.conn)), "waiting")
        snapshot = self.result(first)
        self.assertFalse(snapshot["late"])
        self.assertEqual(snapshot["deadline"], "2026-12-08T20:15:00+08:00")
        self.assertEqual(snapshot["datasets"]["payment"], {
            "received": 1, "expected": 2, "rows": 45, "checkedFen": "90000", "late": False,
            "missing": ["payment-2.csv"]
        })
        self.assertEqual(snapshot["datasets"]["refund"]["rows"], 0)
        self.assertEqual(snapshot["datasets"]["refund"]["missing"], [])
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertIsNone(self.conn.execute("SELECT FROM tw.current_fact WHERE source='timely'").fetchone())
            self.assertIsNone(self.conn.execute(
                "SELECT result->>'net_fen' FROM tw.latest_metric WHERE source='timely'").fetchone()[0])
        last = self.accepted("timely", "20:15:00")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        self.assertFalse(self.result(last)["late"])
        self.assertNotIn("checkedFen", self.result(last)["datasets"]["payment"])
        self.assertEqual(snapshot, self.result(first))
        late = self.accepted("delayed", "20:15:00.000001")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        self.assertTrue(self.result(late)["late"])
        self.assertTrue(self.result(late)["datasets"]["refund"]["late"])

    def test_only_delayed_datasets_are_late(self):
        first = self.accepted("parts", "20:01:00", partial=True)
        self.assertEqual(execute(self.conn, claim(self.conn)), "waiting")
        last = self.accepted("parts", "20:16:00")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        groups = self.result(last)["datasets"]
        self.assertTrue(groups["line"]["late"])
        self.assertTrue(groups["payment"]["late"])
        self.assertFalse(groups["inventory"]["late"])
        self.assertFalse(groups["refund"]["late"])
        self.assertEqual(groups["payment"]["rows"], 90)
        self.assertFalse(self.result(first)["late"])

    def test_supplement(self):
        self.enqueue("uploaded", day="01")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        job = self.enqueue("uploaded", partial=True)
        lease = claim(self.conn)
        self.assertIsNone(claim(self.conn))
        self.assertEqual(execute(self.conn, lease), "waiting")
        waiting = self.result(job)
        self.assertIn("payment-2.csv", waiting["missing"])
        self.assertEqual([waiting[k] for k in ("store", "source", "start", "end")],
                         ["B", "uploaded", "2026-12-08T18:00:00+08:00", "2026-12-08T20:00:00+08:00"])
        self.enqueue("uploaded")
        self.assertEqual(execute(self.conn, claim(self.conn)), "succeeded")
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertEqual(self.conn.execute("""
                SELECT stale,result->'net_fen' FROM tw.latest_metric WHERE source='uploaded'
            """).fetchall(), [(False,180000)] * 2)

    def test_rejections(self):
        job = self.enqueue("tamper")
        with psycopg.connect(user="tw_migrate") as db:
            db.execute("""
                UPDATE tw.upload_file SET content='modified'
                WHERE upload_id=%s AND filename='payment-1.csv'
            """, (job,))
        self.assertEqual(execute(self.conn, claim(self.conn)), "rejected")
        self.assertEqual(self.result(job)["reason"], "digest mismatch")
        job = self.enqueue("invalid", corrupt=True)
        self.assertEqual(execute(self.conn, claim(self.conn)), "rejected")
        self.assertEqual(self.result(job), {"file":"payment-1.csv","row":2,"reason":"amount_fen",
                                            "deadline":"2026-12-08T20:15:00+08:00"})
        job = self.enqueue("mixed", wrong=True)
        self.assertEqual(execute(self.conn, claim(self.conn)), "rejected")
        self.assertEqual(self.result(job)["reason"], "store not authorized")
        with self.assertRaises(psycopg.errors.InsufficientPrivilege):
            with psycopg.connect(user="tw_api") as api:
                scope(api, FIRST)
                api.execute("SELECT content FROM tw.upload_file")

    def test_expiry_and_revoke(self):
        job = self.enqueue("expires")
        lease = claim(self.conn)
        with psycopg.connect(user="tw_migrate", autocommit=True) as admin:
            admin.execute("UPDATE tw.upload SET lease_until=now() WHERE upload_id=%s", (job,))
            replacement = claim(self.conn)
            with self.assertRaises(LeaseLost):
                execute(self.conn, lease)
            admin.execute("UPDATE tw.member SET can_import=false WHERE account_id=%s", (self.actor,))
            try:
                self.assertEqual(execute(self.conn, replacement), "failed")
                self.assertIsNone(admin.execute("SELECT FROM tw.delivery WHERE source='expires'").fetchone())
            finally:
                admin.execute("UPDATE tw.member SET can_import=true WHERE account_id=%s", (self.actor,))
