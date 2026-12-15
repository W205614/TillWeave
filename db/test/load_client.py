"""Local mixed-load rehearsal. All accounts and amounts are synthetic."""
from collections import defaultdict
from concurrent.futures import FIRST_EXCEPTION, ThreadPoolExecutor, wait
import json
from math import ceil
import os
import subprocess
from time import monotonic, sleep

import httpx

FIRST = "/companies/a0000000-0000-0000-0000-000000000001"
SECOND = "/companies/b0000000-0000-0000-0000-000000000002"
samples = defaultdict(list)


def connect(tenant, login='viewer'):
    client = httpx.Client(base_url=os.environ["TW_API_ORIGIN"]+"/api", timeout=30, trust_env=False)
    for path, data in [("/login", {"username": login, "password": os.environ["TW_DEMO_PASSWORD"]}),
                       ("/session"+tenant, {})]:
        client.headers["X-CSRF-TOKEN"] = client.get("/csrf").raise_for_status().json()["token"]
        client.post(path, data=data).raise_for_status()
    return client


def query(client, name, route, post=False, **params):
    start = monotonic()
    result = client.request("POST" if post else "GET", route, params=params).raise_for_status()
    samples[name].append(round((monotonic()-start)*1000, 2))
    return result


def report(client, label=""):
    overview = query(client, label+"overview", FIRST+"/overview", source="load").json()
    assert overview["phase"] == "ended" and overview["day"] == "2026-11-30"
    assert overview["current"]["net"] == "20000.00" and overview["current"]["orders"] == 1000
    assert overview["difference"] == "0.00" and overview["comparable"] == 10
    return overview


def inspect(client, label="", index=0):
    row = report(client, label)["rows"][index]
    details = query(client, label+"drill", FIRST+"/stores/"+row["store"]["id"]+"/investigation",
                    current=row["current"]["version"], baseline=row["baseline"]["version"]).json()
    assert details["paidChange"] == "0.00" and len(details["products"]) == 2
    assert all(p["label"] and p["category"] for p in details["products"])
    assert not details["stale"]


def watch_database():
    db = os.environ["TW_TEST_DB"]
    sql = """select count(*) filter(where usename in ('tw_api','tw_worker')),
                    count(*) filter(where wait_event_type='Lock'),
                    (select count(*) from tw.recompute where state='queued'),
                    (select count(*) from tw.recompute where state='running'),
                    (select count(*) from tw.recompute where state='succeeded')
             from pg_stat_activity"""
    containers = subprocess.check_output(["docker", "ps", "-q", "--filter",
        "label=com.docker.compose.project="+os.environ["COMPOSE_PROJECT_NAME"]], text=True).split()
    while monotonic() < end:
        stats = subprocess.check_output(["docker", "exec", db, "psql", "-XAt", "-U", "postgres", "-d", "tillweave", "-c", sql],
                                        text=True).strip()
        memory = subprocess.check_output(["docker", "stats", "--no-stream", "--format",
            "{{.Name}}={{.MemUsage}}", *containers], text=True).splitlines()
        print("sample", int(monotonic()-start), stats, *memory, flush=True)
        sleep(8)


def exercise(i, client):
    n = 0
    while monotonic() < end:
        if i < 10:
            inspect(client, index=(i+n) % 10)
            sleep(.25)
        elif i == 10:
            trace = report(client)["trace"]
            csv = query(client, "export", FIRST+"/exports/"+trace, True).content
            assert b"20000.00" in csv
            sleep(2)
        elif i < 13:
            version = versions[(2*n+i-11) % len(versions)]
            ticket = query(client, "queue", FIRST+"/recomputations/"+version, True).json()
            assert ticket["state"] in ("queued", "running", "succeeded")
            sleep(2)
        else:
            other = query(client, "second", SECOND+"/overview").json()
            assert len(other["rows"]) == 1 and other["rows"][0]["current"]["amounts"]["net"] == "140.00"
            if n == 1:
                version = other["rows"][0]["current"]["version"]
                query(operator, "other_queue", SECOND+"/recomputations/"+version, True)
                begin = monotonic()
                while True:
                    jobs = operator.get(SECOND+"/recomputations").raise_for_status().json()
                    if jobs[0]["state"] == "succeeded":
                        break
                    assert jobs[0]["state"] in ("queued", "running") and monotonic()-begin < 30
                    sleep(.1)
                print("second completion ms", round(1000*(monotonic()-begin)))
            sleep(1)
        n += 1


def summarize():
    for key, values in samples.items():
        ordered = sorted(values)
        print(key, json.dumps({"count": len(values),
            "p50": ordered[ceil(.5*len(values))-1], "p95": ordered[ceil(.95*len(values))-1],
            "max": ordered[-1]}))


if __name__ == "__main__":
    if not __debug__ or not os.environ["COMPOSE_PROJECT_NAME"].startswith("tillweave-load-"):
        raise SystemExit("Expected an isolated test project and enabled assertions")
    clients = [connect(FIRST) for _ in range(11)] + [connect(FIRST, "operator") for _ in range(2)]
    clients.append(connect(SECOND))
    operator = connect(SECOND, "operator")
    inspect(clients[0], "first_")
    for _ in range(20):
        inspect(clients[0], "single_")
    # Newer demo windows sort before the load fixtures. Row 21 only signals a next page.
    versions = []
    page = 0
    while len(versions) < 600:
        rows = clients[11].get(FIRST+"/recomputations", params={"page": page}).raise_for_status().json()
        versions.extend(row["version"] for row in rows[:20] if row["source"] == "load")
        if len(rows) <= 20:
            break
        page += 1
    versions = versions[:600]
    assert len(set(versions)) == 600
    summarize()
    start = monotonic()
    end = start+600
    with ThreadPoolExecutor(max_workers=15) as pool:
        workers = [pool.submit(exercise, i, c) for i, c in enumerate(clients)] + [pool.submit(watch_database)]
        try:
            finished, _ = wait(workers, return_when=FIRST_EXCEPTION)
            for task in finished:
                task.result()
        finally:
            end = monotonic()
            summarize()
    cutoff = monotonic()+90
    while True:
        status = subprocess.check_output(["docker", "exec", os.environ["TW_TEST_DB"], "psql", "-XAt",
            "-U", "postgres", "-d", "tillweave", "-c",
            "select count(*) filter(where state<>'succeeded'),count(*),"
            "max(extract(epoch from claimed_at-created_at)) from tw.recompute"], text=True).strip()
        pending, count, delay = status.split("|")
        if pending == "0":
            print("Jobs completed", count, "maximum queue seconds", delay)
            assert int(count) == len(samples["queue"])+1
            break
        assert monotonic() < cutoff, status
        sleep(2)
    print("Verified mixed workload")
