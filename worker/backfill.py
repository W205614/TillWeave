"""Evaluate pre-migration, current publications for one authorized store."""
import argparse
from uuid import UUID

import psycopg

from worker.declines import evaluate, lock_store
from worker.delivery import scope
from worker.publication import DEFINITION


def backfill(conn, tenant, code):
    with conn.transaction():
        scope(conn, tenant)
        store, = conn.execute("SELECT tw.lock_active_store(%s)", (code,)).fetchone()
        if store is None:
            raise LookupError("store unavailable")
        lock_store(conn, tenant, store)
        generation, = conn.execute("SELECT tw.lock_generation(%s)", (store,)).fetchone()
        rows = conn.execute("""
            SELECT version_id FROM tw.metric_version
            WHERE store_id=%s AND definition=%s AND generation=%s
        """, (store, DEFINITION, generation)).fetchall()
        evaluate(conn, [row[0] for row in rows])
        return len(rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("tenant", type=UUID)
    parser.add_argument("store")
    args = parser.parse_args()
    with psycopg.connect(autocommit=True) as connection:
        print("Windows checked:", backfill(connection, args.tenant, args.store))
