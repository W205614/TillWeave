import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier

import psycopg

from demo.generate import generate
from worker.delivery import receive, scope
from worker.jobs import claim, execute, finish, LeaseLost, submit
from worker.publication import calculate, publish_locked, StaleInput
from worker.test_delivery import FIRST, SECOND, load
from worker.test_publication import dinner


class Jobs(unittest.TestCase):
    def setUp(self):
        self.conn = psycopg.connect(autocommit=True)
        self.addCleanup(self.conn.close)

    def test_claim_skips_locked_job_without_stranding_another_tenant(self):
        # Give SECOND the most recent lease so FIRST is considered first.
        submit(self.conn, SECOND, dinner("A", "recent"))
        execute(self.conn, claim(self.conn))
        locked = submit(self.conn, FIRST, dinner("A", "locked"))
        other = submit(self.conn, SECOND, dinner("A", "available"))
        with psycopg.connect(user="postgres") as admin:
            admin.execute("SELECT FROM tw.recompute WHERE job_id=%s FOR UPDATE", (locked,))
            lease = claim(self.conn)
            self.assertIsNotNone(lease)
            self.assertEqual(lease.job, other)
            self.assertIsNone(claim(self.conn))
        execute(self.conn, lease)
        released = claim(self.conn)
        self.assertEqual(released.job, locked)
        execute(self.conn, released)

    def test_claim_during_report(self):
        job = submit(self.conn, FIRST, dinner("A", "reader"))
        with psycopg.connect(user="tw_api") as reader:
            scope(reader, FIRST)
            self.assertIsNotNone(reader.execute(
                "SELECT FROM tw.tenant WHERE tenant_id=%s FOR SHARE", (FIRST,)).fetchone())
            lease = claim(self.conn)
        self.assertIsNotNone(lease)
        self.assertEqual(lease.job, job)
        execute(self.conn, lease)

    def test_expiration_and_replay(self):
        w = dinner("A", "expire")
        gate = Barrier(2, timeout=10)

        def request(_):
            with psycopg.connect(autocommit=True) as conn:
                gate.wait()
                return submit(conn, FIRST, w)

        with ThreadPoolExecutor(max_workers=2) as pool:
            one, two = list(pool.map(request, range(2)))
        self.assertEqual(one, two)
        old = claim(self.conn)
        prepared = calculate(self.conn, FIRST, [w])
        # Only the isolated test administrator advances lease expiry.
        with psycopg.connect(user="postgres") as admin:
            admin.execute("UPDATE tw.recompute SET lease_until=now() WHERE job_id=%s", (one,))
        new = claim(self.conn)
        self.assertEqual(old.job, new.job)
        self.assertNotEqual(old.attempt, new.attempt)
        with self.assertRaises(LeaseLost), self.conn.transaction():
            scope(self.conn, FIRST)
            version = publish_locked(self.conn, FIRST, prepared)[w]
            finish(self.conn, old, "succeeded", version)
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertIsNone(self.conn.execute(
                "SELECT FROM tw.metric_version WHERE source='expire'").fetchone())
        actual = execute(self.conn, new)
        self.assertEqual(submit(self.conn, FIRST, w), one)
        self.assertIsNone(claim(self.conn))
        with self.conn.transaction():
            scope(self.conn, FIRST)
            self.assertEqual(self.conn.execute(
                "SELECT state,version_id FROM tw.recompute WHERE job_id=%s", (one,)
            ).fetchone(), ("succeeded", actual))

    def test_fair_claim(self):
        with psycopg.connect(user="tw_api") as reader:
            scope(reader, FIRST)
            reader.execute("SELECT FROM tw.tenant WHERE tenant_id=%s FOR SHARE", (FIRST,))
            self.check_fair_claim()

    def check_fair_claim(self):
        for source in ("bulk1","bulk2","bulk3"):
            submit(self.conn, FIRST, dinner("A", source))
        small = submit(self.conn, SECOND, dinner("A", "small"))
        gate = Barrier(2, timeout=10)

        def pick(_):
            with psycopg.connect(autocommit=True) as conn:
                gate.wait()
                return claim(conn)

        with ThreadPoolExecutor(max_workers=2) as pool:
            leases = list(pool.map(pick, range(2)))
        leases.append(claim(self.conn))
        self.assertEqual(sum(lease.tenant == FIRST for lease in leases), 2)
        self.assertIn(small, [lease.job for lease in leases[:2]])
        self.assertIsNone(claim(self.conn))
        for lease in leases:
            execute(self.conn, lease)
        execute(self.conn, claim(self.conn))
        self.assertIsNone(claim(self.conn))

    def test_queued_request_loses_access(self):
        with psycopg.connect(user="tw_migrate", autocommit=True) as admin:
            actor, = admin.execute("""
                INSERT INTO tw.account(login,password_hash) VALUES ('batch','disabled')
                RETURNING account_id
            """).fetchone()
            admin.execute("""
                INSERT INTO tw.member(tenant_id,account_id,role,can_recompute) VALUES (%s,%s,'DATA',true)
            """, (FIRST, actor))
            admin.execute("""
                INSERT INTO tw.store_grant SELECT tenant_id,%s,store_id FROM tw.store
                WHERE code='A' AND tenant_id=%s
            """, (actor, FIRST))
            window = dinner("A", "restricted")
            submit(self.conn, FIRST, window, actor)
            lease = claim(self.conn)
            admin.execute("UPDATE tw.member SET can_recompute=false WHERE account_id=%s", (actor,))
            with self.assertRaises(PermissionError):
                execute(self.conn, lease)
            self.assertEqual(admin.execute("""
                SELECT state,version_id FROM tw.recompute WHERE job_id=%s
            """, (lease.job,)).fetchone(), ("failed", None))
            admin.execute("UPDATE tw.member SET can_recompute=true WHERE account_id=%s", (actor,))
            submit(self.conn, FIRST, window, actor)
            self.assertIsNotNone(execute(self.conn, claim(self.conn)))
            submit(self.conn, FIRST, dinner("B", "restricted"), actor)
            with self.assertRaises(PermissionError):
                execute(self.conn, claim(self.conn))

    def test_disabled_before_execution(self):
        window = dinner("C", "disabled")
        job = submit(self.conn, FIRST, window)
        lease = claim(self.conn)
        with psycopg.connect(user="tw_api", autocommit=True) as api:
            def enable(active):
                with api.transaction():
                    scope(api, FIRST)
                    api.execute("UPDATE tw.store SET active=%s WHERE code='C'", (active,))

            enable(False)
            try:
                with self.assertRaises(LookupError):
                    execute(self.conn, lease)
                with self.conn.transaction():
                    scope(self.conn, FIRST)
                    self.assertEqual(self.conn.execute(
                        "SELECT state,version_id FROM tw.recompute WHERE job_id=%s", (job,)
                    ).fetchone(), ("failed", None))
            finally:
                enable(True)
        self.assertNotEqual(submit(self.conn, FIRST, window), job)
        execute(self.conn, claim(self.conn))

    def test_stale_requeued_once(self):
        window = dinner("A", "stale")
        submit(self.conn, FIRST, window)
        lease = claim(self.conn)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "data"
            generate(root, "complete")
            raw, files = load(root / "first/A-2026-12-08")
            receive(self.conn, FIRST, {"A"}, raw.replace(b'"demo"', b'"stale"'), files)
        with self.assertRaises(StaleInput):
            execute(self.conn, lease)
        replacement = claim(self.conn)
        self.assertNotEqual(replacement.job, lease.job)
        self.assertEqual(submit(self.conn, FIRST, window), replacement.job)
        execute(self.conn, replacement)
        self.assertIsNone(claim(self.conn))
