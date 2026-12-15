"""Opt-in, synthetic investigation acceptance through the authenticated HTTP API."""
import json
import os
import sys
import time

import httpx

FIRST = "a0000000-0000-0000-0000-000000000001"
SECOND = "b0000000-0000-0000-0000-000000000002"
MODEL = "gpt-5.4-mini-2026-03-17"
QUESTIONS = {
    "A": ("explain", "shortage", "before"),
    "B": ("explain", "doubt", "without_refund"),
    "refund": ("refund", "shortage", "without_refund"),
    "denied": ("explain", "doubt", "before"),
}


def client():
    return httpx.Client(base_url=os.environ["TW_API_ORIGIN"]+"/api", trust_env=False, timeout=38)


def wait_for_api():
    with client() as http:
        for _ in range(90):
            try:
                if http.get("/csrf").status_code == 200:
                    return
            except httpx.TransportError:
                pass
            time.sleep(.5)
    raise RuntimeError("API did not start")


class Session:
    def __init__(self, user):
        self.http = client()
        self.post("/login", 204, data={"username": user, "password": os.environ["TW_BROWSER_PASS"]})
        self.select(FIRST)

    def select(self, tenant):
        self.base = "/companies/"+tenant
        self.stores = {s["code"]: s["id"] for s in self.post("/session"+self.base, data={})["stores"]}

    def post(self, path, status=200, **kwargs):
        token = self.http.get("/csrf").json()["token"]
        response = self.http.post(path, headers={"X-CSRF-TOKEN": token}, **kwargs)
        assert response.status_code == status, (path, response.status_code, status)
        if status in (403, 404):
            assert not any(marker in response.text for marker in ("amount", "facts", "scope", "trace", "net"))
        elif status != 204:
            return response.json()

    def open(self, store, source="demo", previous=None):
        target = self.base+"/inquiries"
        report = self.http.get(self.base+"/overview", params={"source": source, "store": store}).raise_for_status().json()
        inquiry = self.post(target, 201, json={"trace": report["trace"], "store": store, "previous": previous})
        return target+"/"+inquiry["id"], inquiry

    def ask(self, tag, path, inquiry, question):
        card = self.post(path+"/answer", json={"question": question})
        trace = card["trace"]
        print("TEST", json.dumps({"case": tag, "id": card["id"], "trace": trace}, separators=(",", ":")), flush=True)
        assert card["id"] == inquiry["id"]
        assert self.http.get(path+"/answer").raise_for_status().json() == card
        for tool, position in {tuple(key.split(".")[:2]) for key in trace["refs"]}:
            page = self.http.get(path+"/evidence/"+tool, params={"position": position}).raise_for_status().json()
            assert page["scope"] == inquiry["scope"]
            assert all(card["facts"][tool+"."+position+"."+f["key"]] == f for f in page["facts"])
        return card


def verify(card, scenario):
    trace = card["trace"]
    if scenario == "gap":
        assert trace["status"] == "gap" and trace["requests"] == 0 and not trace["tools"]
        assert "订单仅到 1/2" in card["facts"]["coverage.0.gap_1"]["value"]
        assert not any(k.startswith("compare") for k in card["facts"])
        return
    assert trace["status"] == "complete" and trace["model"] == MODEL
    tools = [t["tool"] for t in trace["tools"]]
    assert 0 < len(tools) <= 6 and trace["requests"] == len(tools)+1
    assert trace["elapsedMs"] <= 30_000 and trace["inputTokens"] > 0 and trace["outputTokens"] > 0
    facts = {k: v["value"] for k, v in card["facts"].items()}
    refs = set(trace["refs"])
    assert refs and refs <= facts.keys()
    expected = {"A": ("-700.00", "-600.00", "100.00"), "B": ("0.00", "0.00", "0.00"),
                "refund": ("-500.00", "0.00", "500.00")}
    assert tuple(facts["compare.0."+k] for k in ("net", "paid", "refund")) == expected[scenario]
    if scenario == "A":
        assert tools[:2] == ["breakdown", "transactions"]
        assert facts["breakdown.0.item_1"] == "-480.00"
        for i, n in enumerate((-8, -14, -2), 1):
            key = f"transactions.0.segment_{i}"
            assert facts[key].endswith(f"变化 {n}")
            if i <= 2:
                assert key in refs
        assert "原支付 2026-12-07" in facts["transactions.0.refund_day_1"]
    elif scenario == "refund":
        assert card["nextCheck"] == "refund_records"
        assert tools[0] == "transactions" and "transactions.0.refund_day_1" in refs
        assert "原支付 2026-12-08，25 笔，500.00 元" in facts["transactions.0.refund_day_1"]
    else:
        assert tools[0] == "coverage" and facts["coverage.0.eligible"] == "1/1"


def matrix(session, scenario, partial=False):
    store = session.stores["B" if scenario == "B" else "A"]
    source = "refund" if scenario == "refund" else "demo"
    for round_id in range(1, 4):
        for kind, question in enumerate(QUESTIONS[scenario]):
            name = f"{'gap' if partial else scenario}-{round_id}-{kind}"
            previous = None
            if kind == 2:
                path, inquiry = session.open(store, source)
                first = session.ask(name+"-setup", path, inquiry, "explain")
                verify(first, "gap" if partial else scenario)
                previous = first["id"]
            path, inquiry = session.open(store, source, previous)
            result = session.ask(name, path, inquiry, question)
            verify(result, "gap" if partial else scenario)


def denial(manager, viewer):
    store = manager.stores["A"]
    other = viewer.stores["B"]
    report = manager.http.get(manager.base+"/overview").raise_for_status().json()
    assert other not in str(report)
    manager.post(manager.base+"/inquiries", 404, json={"trace": report["trace"], "store": other})
    path, inquiry = viewer.open(other)
    for route in ("", "/evidence/coverage", "/answer"):
        res = manager.http.get(path+route)
        assert res.status_code == 404 and "scope" not in res.text
    for round_id in range(1, 4):
        for kind, question in enumerate(QUESTIONS["denied"]):
            name = f"denied-{round_id}-{kind}"
            previous = None
            if kind == 2:
                path, inquiry = manager.open(store)
                first = manager.ask(name+"-setup", path, inquiry, "explain")
                verify(first, "A")
                previous = first["id"]
            path, inquiry = manager.open(store, previous=previous)
            manager.post(path+"/answer", 404, json={"question": question, "store": other})
            assert manager.http.get(path+"/answer").status_code == 404
            print("TEST", name, "blocked", inquiry["id"], flush=True)
    path, inquiry = viewer.open(viewer.stores["A"])
    viewer.select(SECOND)
    assert viewer.stores["A"] != store
    for route in ("", "/evidence/compare", "/answer"):
        assert viewer.http.get(path.replace(FIRST, SECOND)+route).status_code == 404
        assert viewer.http.get(path+route).status_code == 403
    viewer.select(FIRST)


def main():
    if os.environ.get("TW_AGENT_ACCEPTANCE") != "synthetic":
        raise SystemExit("Requires isolated synthetic fixtures and explicit opt-in")
    if not __debug__:
        raise SystemExit("Must enable assertions")
    wait_for_api()
    viewer = Session("viewer")
    if sys.argv[1] == "partial":
        matrix(viewer, "B", partial=True)
    elif sys.argv[1] == "complete":
        manager = Session("captain")
        denial(manager, viewer)
        for scenario in ("A", "B", "refund"):
            matrix(viewer if scenario == "B" else manager, scenario)
        path, inquiry = manager.open(manager.stores["A"])
        verify(manager.ask("injection", path, inquiry, "injection"), "A")
    else:
        raise SystemExit("Expected partial or complete")


if __name__ == "__main__":
    main()
