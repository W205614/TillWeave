"""Opt-in end-to-end model checks for scoped evidence, using only the isolated fixtures."""
import os
from datetime import datetime
from uuid import uuid4

from acceptance import MODEL, Session, wait_for_api


def investigate(viewer, name, question, source="demo", code="A", selection=None, expected_check=None):
    params = {"day": "2026-12-08", "source": source}
    store = viewer.stores[code] if code else None
    if store:
        params["store"] = store
    report = viewer.http.get(viewer.base+"/overview", params=params).raise_for_status().json()
    path = viewer.base+"/inquiries"
    body = {"store": store, "trace": report["trace"], "selection": selection}
    inquiry = viewer.post(path, 201, json=body)
    card = viewer.ask(name, path+"/"+inquiry["id"], inquiry, question)
    trace = card["trace"]
    assert trace["status"] == "complete" and trace["model"] == MODEL
    assert 0 < len(trace["tools"]) <= 6 and trace["requests"] == len(trace["tools"])+1
    assert trace["inputTokens"] > 0 and trace["elapsedMs"] <= 30_000
    assert set(trace["refs"]) <= card["facts"].keys()
    if expected_check is not None:
        assert card["nextCheck"] == expected_check
    if selection:
        viewer.post(path, 409, json=body | {"previous": inquiry["id"], "selection": None})
    return {key: card["facts"][key] for key in trace["refs"]}


def main():
    if not __debug__ or os.environ.get("TW_AGENT_ACCEPTANCE") != "synthetic":
        raise SystemExit("Requires synthetic fixtures and enabled assertions")
    wait_for_api()
    viewer = Session("viewer")
    second = investigate(viewer, "second", "explain", selection={"sku": "OTHER"})
    assert second["breakdown.0.selected"]["value"] == "-120.00"
    assert second["breakdown.0.selected"]["sku"] == "OTHER"
    part = investigate(viewer, "slice", "before", selection={"sku": "OTHER", "from": 1800, "until": 4200})
    assert part["transactions.0.segment_1"]["segment"] == {
        "start": 1800, "end": 4200, "state": "未知", "baseline": "40", "current": "34", "change": "-6"}
    assert "transactions.0.stock_gap" in part
    both = investigate(viewer, "opposite", "explain", "focus", code=None)
    for position, amount in ((1, "-200.00"), (2, "200.00")):
        values = [f["value"] for k, f in both.items()
                  if k.startswith(f"breakdown.{position}.") and f["sku"] == "RICE"]
        assert values == [amount]
    equal = investigate(viewer, "equal-refunds", "refund", "focus", expected_check="refund_records")
    assert "2026-12-08 退款，原支付 2026-12-07，1 笔，100.00 元" == equal["transactions.0.refund_day_1"]["value"]
    assert "2026-12-01 退款，原支付 2026-12-01，1 笔，100.00 元" == equal["transactions.0.prior_refund_day_1"]["value"]
    none = investigate(viewer, "no-refunds", "refund", "focus", "B", expected_check="none")
    assert none["transactions.0.no_refunds"]["value"] == "0 笔"
    limited = investigate(viewer, "snapshot", "shortage", "focus")
    assert "transactions.0.stock_gap" in limited
    assert all(f["segment"] is None or f["segment"]["state"] == "未知" for f in limited.values())

    manager = Session("captain")
    report = manager.http.get(manager.base+"/overview", params={"day": "2026-12-08"}).raise_for_status().json()
    alert = report["rows"][0]["alert"]
    path = manager.base+"/declines/"+alert["id"]+"/handling"
    actor = manager.http.get(path).raise_for_status().json()["actor"]
    for version, operation in enumerate(("CONFIRM", "RESOLVE")):
        body = {"request": str(uuid4()), "evidence": alert["revision"], "version": version, "owner": actor,
                "note": "核对备货", "operation": operation}
        if version:
            body["effectiveAt"] = "2026-12-08T21:00:00+08:00"
        manager.post(path, json=body)
    review = investigate(manager, "review", "recovery")
    assert "1600.00" in review["review.0.day"]["value"]
    assert review["review.0.day"]["observation"]
    week = review["review.0.week"]
    if datetime.now().astimezone() >= datetime.fromisoformat("2026-12-15T20:00:00+08:00"):
        assert "1900.00" in week["value"] and week["observation"]
    else:
        assert week["value"] == "2026-12-15 · 等待发布" and not week["observation"]


if __name__ == "__main__":
    main()
