"""Run the database-backed job consumer, without opening a network listener."""
import logging
import time

import psycopg

from worker import jobs, uploads
from worker.jobs import LeaseLost
from worker.publication import StaleInput


def run(conn):
    queues = (jobs, uploads)
    while True:
        for queue in queues:
            lease = queue.claim(conn)
            if lease:
                break
        else:
            time.sleep(1)
            continue
        queues = (uploads, jobs) if queue is jobs else (jobs, uploads)
        try:
            queue.execute(conn, lease)
        except (StaleInput, LeaseLost) as error:
            logging.info("%s job=%s", type(error).__name__, lease.job)
        except (LookupError, PermissionError) as error:
            logging.warning("%s job=%s", type(error).__name__, lease.job)
        except psycopg.Error as error:
            logging.error("database error job=%s state=%s", lease.job, error.sqlstate)
            if conn.broken:
                raise SystemExit(1) from None


if __name__ == "__main__":
    with psycopg.connect(autocommit=True) as connection:
        run(connection)
