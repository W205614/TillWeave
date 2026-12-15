import csv
import json
import tempfile
import unittest
from pathlib import Path

from demo.generate import generate


class Deliveries(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name) / "data"
        generate(self.root, "partial")

    def rows(self, path, name="payment-1"):
        with (self.root / path / (name + ".csv")).open(encoding="utf-8", newline="") as f:
            return list(csv.DictReader(f))

    def total(self, path, name="payment-1"):
        return sum(int(row["amount_fen"]) for row in self.rows(path, name))

    def test_controls(self):
        base = "first/A-2026-12-01"
        today = "first/A-2026-12-08"
        self.assertEqual([len(self.rows(base)), len(self.rows(today))], [100, 70])
        self.assertEqual([self.total(base), self.total(today)], [200000, 140000])
        self.assertEqual([self.total(base, "refund-1"), self.total(today, "refund-1")], [4000, 14000])
        previous = self.rows("first/A-2026-12-07")[0]
        self.assertEqual(self.rows(today, "refund-1")[-1]["order_id"], previous["order_id"])
        self.assertEqual(previous["amount_fen"], "10000")
        for directory, expected in ((base, [10, 14, 6]), (today, [2, 0, 4])):
            times = {p["order_id"]: p["paid_at"][11:16] for p in self.rows(directory)}
            rice = [times[r["order_id"]] for r in self.rows(directory, "line-1") if r["sku"] == "RICE"]
            self.assertEqual([sum(lo <= t < hi for t in rice) for lo, hi in
                              [("18:00", "18:30"), ("18:30", "19:10"), ("19:10", "20:00")]], expected)
        self.assertEqual([(i["changed_at"][11:16], i["available"]) for i in self.rows(today, "inventory-1")],
                         [("18:00", "100"), ("18:30", "0"), ("19:10", "20")])
        second = "second/A-2026-12-08"
        self.assertEqual(self.rows(today)[0]["order_id"], self.rows(second)[0]["order_id"])
        self.assertEqual(self.total(second), 14000)
        self.assertEqual(self.total("refund/A-2026-12-08", "refund-1"), 50000)

    def test_stages(self):
        b = "first/B-2026-12-08"
        self.assertEqual(self.total(b), 90000)
        self.assertEqual(max(p["paid_at"] for p in self.rows(b))[11:16], "19:59")
        self.assertFalse((self.root / b / "payment-2.csv").exists())
        self.assertEqual(self.rows(b, "refund-1"), [])
        self.assertEqual(self.total("correction/A-2026-12-08"), 140000)
        partial = self.root
        for stage in ("complete", "next", "review"):
            self.root = partial.parent / stage
            generate(self.root, stage)
            self.assertEqual(self.total(b, "payment-2"), 90000)
            self.assertEqual(self.total("correction/A-2026-12-08"), 200000)
            self.assertEqual((self.root / "first/A-2026-12-09").exists(), stage != "complete")
            self.assertEqual((self.root / "first/A-2026-12-15").exists(), stage == "review")
            for f in (partial / b).iterdir():
                self.assertEqual(f.read_bytes(), (self.root / b / f.name).read_bytes())
            for path in self.root.glob("*/*/manifest.json"):
                data = json.loads(path.read_text(encoding="utf-8"))
                for part in data["files"]:
                    rows = self.rows(path.parent, Path(part["file"]).stem)
                    self.assertEqual(len(rows), part["rows"])
                    if part["amount_fen"] is not None:
                        self.assertEqual(sum(int(r["amount_fen"]) for r in rows), part["amount_fen"])

    def test_no_overwrite(self):
        with self.assertRaises(FileExistsError):
            generate(self.root, "complete")
