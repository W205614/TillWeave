"""Deterministic source deliveries. Each directory belongs to one upload identity."""
import argparse
import csv
import json
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path

DAY = date(2026, 12, 8)
ZONE = timezone(timedelta(hours=8))
STAGES = ("partial", "complete", "next", "review")
FIELDS = {
    "payment": ("order_id", "payment_id", "paid_at", "amount_fen"),
    "line": ("order_id", "line_id", "sku", "quantity", "amount_fen"),
    "refund": ("order_id", "refund_id", "refunded_at", "amount_fen"),
    "inventory": ("sku", "changed_at", "available"),
}


def instant(start, minute):
    return (start + timedelta(minutes=minute)).isoformat()


def orders(start, store, minutes, unit):
    payments, lines = [], []
    for number, (minute, sku) in enumerate(minutes, 1):
        key = f"{store}-{start.date()}-{number}"
        payments.append((key, f"P-{key}", instant(start, minute), unit))
        lines.append((key, "1", sku, 1, unit))
    return payments, lines


def dinner(count, rice, last=False):
    minutes = [(start + i, "RICE") for start, qty in zip((0, 30, 70), rice)
               for i in range(qty)]
    minutes.extend((i % 120, "OTHER") for i in range(count - len(minutes)))
    if last:
        minutes[-1] = (119, "OTHER")
    return minutes


def delivery(root, store, offset, count, rice=(0, 0, 0), *, unit=2000, returns=0,
             cross_day=False, shortage=False, stock=100, split=False, partial=False,
             revision=1, start_hour=18):
    day = DAY + timedelta(days=offset)
    start = datetime.combine(day, time(start_hour), ZONE)
    directory = root / f"{store}-{day}"
    directory.mkdir(parents=True)
    minutes = dinner(count, rice, split)
    if split:
        # A recent timestamp in shard one is insufficient proof of completion.
        minutes[44], minutes[-1] = minutes[-1], minutes[44]
    payments, lines = orders(start, store, minutes, unit)
    refunds = [(payments[i][0], f"R-{payments[i][0]}", instant(start, 80 + i), unit)
               for i in range(returns)]
    if cross_day:
        refunds.append((f"A-{day - timedelta(days=1)}-1", "R-previous", instant(start, 90), 10000))
    inventory = [("RICE", instant(start, 0), stock)]
    if shortage:
        inventory.extend([("RICE", instant(start, 30), 0), ("RICE", instant(start, 70), 20)])
    files = []
    for kind, rows in (("payment", payments), ("line", lines),
                       ("refund", refunds), ("inventory", inventory)):
        chunks = [rows[:45], rows[45:]] if split and kind in ("payment", "line") else [rows]
        for part, chunk in enumerate(chunks, 1):
            name = f"{kind}-{part}.csv"
            files.append({"file": name, "rows": len(chunk),
                          "amount_fen": None if kind == "inventory" else sum(row[-1] for row in chunk)})
            if partial and part == 2:
                continue
            with (directory / name).open("w", encoding="utf-8", newline="") as f:
                writer = csv.writer(f)
                writer.writerow(FIELDS[kind])
                writer.writerows(chunk)
    manifest = {"source": "demo", "batch": directory.name, "revision": revision,
                "store": store, "start": instant(start, 0), "end": instant(start, 120),
                "deadline": instant(start, 135), "files": files}
    (directory / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")


def generate(root, stage):
    root.mkdir(parents=True)
    first = root / "first"
    delivery(first, "A", -7, 100, (10, 14, 6), returns=2)
    delivery(first, "A", -1, 1, unit=10000)
    delivery(first, "A", 0, 70, (2, 0, 4), returns=2, cross_day=True, shortage=True)
    delivery(first, "B", -7, 90)
    delivery(first, "B", 0, 90, split=True, partial=stage == "partial")
    delivery(first, "C", 0, 3)
    delivery(root / "second", "A", 0, 4, (1, 1, 1), unit=3500, stock=8)
    if stage in ("next", "review"):
        delivery(first, "A", 1, 80, (7, 9, 5))
    if stage == "review":
        delivery(first, "A", 7, 95, (9, 12, 6))

    for scenario in ("refund", "correction"):
        delivery(root / scenario, "A", -7, 100)
    delivery(root / "refund", "A", 0, 100, returns=25)
    corrected = stage != "partial"
    delivery(root / "correction", "A", 0, 100 if corrected else 70,
             revision=2 if corrected else 1)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("root", type=Path)
    parser.add_argument("--stage", choices=STAGES, default="partial")
    args = parser.parse_args()
    generate(args.root, args.stage)
