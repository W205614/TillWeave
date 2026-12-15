import json
import tempfile
import unittest
from pathlib import Path

from demo.generate import generate
from worker.quality import QualityError, validate


class QualityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name) / "demo"
        generate(cls.root, "partial")

    def setUp(self):
        self.directory = self.root / "first/B-2026-12-08"
        self.raw = (self.directory / "manifest.json").read_bytes()
        self.files = {f.name: f.read_bytes() for f in self.directory.glob("*.csv")}

    def test_all_deliveries(self):
        for path in self.root.glob("*/*/manifest.json"):
            files = {f.name: f.read_bytes() for f in path.parent.glob("*.csv")}
            batch = validate(path.read_bytes(), files, {"A", "B", "C"})
            self.assertEqual(batch.missing, ("payment-2.csv", "line-2.csv")
                             if path.parent == self.directory else ())

    def test_zero_and_partial(self):
        batch = validate(self.raw, self.files, {"B"})
        self.assertEqual(batch.parts["refund-1.csv"].rows, [])
        self.assertEqual(len(batch.parts["payment-1.csv"].rows), 45)
        del self.files["refund-1.csv"]
        self.assertIn("refund-1.csv", validate(self.raw, self.files, {"B"}).missing)

    def test_boundaries(self):
        for raw in (b"{}", b"[]", b'{"store":"A","store":"B"}', b"\xff",
                    self.raw.replace(b'"source"', b'"tenant_id"'),
                    self.raw.replace(b"payment-2", b"payment-1"),
                    self.raw.replace(b"payment-2", b"../payment-2"),
                    self.raw.replace(b"payment-2", b"payment-3"),
                    self.raw.replace(b"90000", b"90001"),
                    self.raw.replace(b"45", b"100001")):
            with self.assertRaises(QualityError):
                validate(raw, self.files, {"B"})
        with self.assertRaisesRegex(QualityError, "not authorized"):
            validate(self.raw, self.files, {"A"})
        with self.assertRaisesRegex(QualityError, "unlisted"):
            validate(self.raw, {**self.files, "extra.csv": b""}, {"B"})

    def test_row_errors_without_raw_values(self):
        name = "payment-1.csv"
        for old, new in ((b"order_id,", b""), (b"18:00:00", b"20:00:00"),
                         (b"+08:00", b"+00:00"), (b"2000", b"20.00"),
                         (b"2000", b"-2000"), (b"2000", b"private-value"),
                         (b"2000", b"\xff"), (b"2000", b'"broken')):
            bad = self.files[name].replace(old, new, 1)
            with self.assertRaises(QualityError) as error:
                validate(self.raw, {**self.files, name: bad}, {"B"})
            self.assertEqual(error.exception.file, name)
            self.assertNotIn("private-value", str(error.exception))

    def test_normalized_manifest(self):
        pretty = json.dumps(json.loads(self.raw), sort_keys=True).encode()
        self.assertEqual(validate(self.raw, self.files, {"B"}).digest,
                         validate(pretty, self.files, {"B"}).digest)
