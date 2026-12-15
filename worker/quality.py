"""Validate an upload in the worker's private staging area before publication."""
import csv
import hashlib
import io
import json
import re
from dataclasses import dataclass
from datetime import datetime, timedelta

COLUMNS = {
    "payment": ["order_id", "payment_id", "paid_at", "amount_fen"],
    "line": ["order_id", "line_id", "sku", "quantity", "amount_fen"],
    "refund": ["order_id", "refund_id", "refunded_at", "amount_fen"],
    "inventory": ["sku", "changed_at", "available"],
}
CODE = re.compile(r"[A-Za-z0-9_-]{1,80}")
PART = re.compile(r"(payment|line|refund|inventory)-([1-9][0-9]?)\.csv")
MAX_BYTES = 16 * 1024 * 1024
MAX_ROWS = 100_000


class QualityError(ValueError):
    def __init__(self, file, row, reason):
        self.file = file
        self.row = row
        self.reason = reason
        self.deadline = None
        super().__init__(f"{file}:{row} {reason}")


@dataclass(frozen=True)
class Part:
    digest: str
    content: bytes
    rows: list[dict]


@dataclass(frozen=True)
class Batch:
    manifest: dict
    digest: str
    parts: dict[str, Part]
    missing: tuple[str, ...]


def unique_keys(items):
    data = dict(items)
    if len(data) != len(items):
        raise ValueError("duplicate key")
    return data


def check(condition, reason):
    if not condition:
        raise ValueError(reason)


def timestamp(value):
    check(isinstance(value, str) and re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\+08:00", value
    ), "timestamp")
    try:
        return datetime.fromisoformat(value)
    except ValueError:
        raise ValueError('timestamp') from None


def read_manifest(content):
    check(len(content) <= 65536, "manifest size")
    data = json.loads(content.decode("utf-8"), object_pairs_hook=unique_keys)
    check(isinstance(data, dict) and data.keys() == {
        "source", "batch", "revision", "store", "start", "end", "deadline", "files"
    }, "manifest fields")
    for key in ("source", "batch", "store"):
        check(isinstance(data[key], str) and CODE.fullmatch(data[key]), key)
    check(type(data["revision"]) is int and 0 < data["revision"] <= 2147483647, "revision")
    start, end, deadline = (timestamp(data[k]) for k in ("start", "end", "deadline"))
    check(start < end <= deadline and start.date() == (end - timedelta(seconds=1)).date(), "window")
    check(isinstance(data["files"], list) and data["files"], "empty delivery")
    groups = {}
    for file in data["files"]:
        check(isinstance(file, dict) and file.keys() == {"file", "rows", "amount_fen"}, "file fields")
        match = isinstance(file["file"], str) and PART.fullmatch(file["file"])
        check(match, "filename")
        kind, number = match.groups()
        groups.setdefault(kind, []).append(int(number))
        check(type(file["rows"]) is int and file["rows"] >= 0, "row control")
        amount = file["amount_fen"]
        if kind == "inventory":
            check(amount is None, "inventory control")
        else:
            check(type(amount) is int and 0 <= amount < 2**63, "amount control")
    for parts in groups.values():
        check(sorted(parts) == list(range(1, len(parts)+1)), "shard sequence")
    check(sum(f["rows"] for f in data["files"]) <= MAX_ROWS, "row limit")
    return data


def parse_part(file, raw, start, end):
    name = file["file"]
    kind = name.split("-")[0]
    rows = []
    line = 0
    try:
        reader = csv.reader(io.StringIO(raw.decode("utf-8"), newline=""), strict=True)
        line = 1
        check(next(reader, None) == COLUMNS[kind], "header")
        for line, values in enumerate(reader, 2):
            check(len(rows) < file["rows"], "unexpected row")
            check(len(values) == len(COLUMNS[kind]), "columns")
            row = dict(zip(COLUMNS[kind], values))
            for key, value in row.items():
                if key.endswith("_at"):
                    timestamp(value)
                    check(start <= value < end, "outside window")
                elif key in ("amount_fen", "quantity", "available"):
                    check(re.fullmatch(r"0|[1-9][0-9]{0,17}", value), key)
                    row[key] = int(value)
                    if key == "quantity" or (key == "amount_fen" and kind != "line"):
                        check(row[key] > 0, key)
                else:
                    check(CODE.fullmatch(value), key)
            rows.append(row)
        check(len(rows) == file["rows"], "row count")
        if kind != "inventory":
            check(sum(r["amount_fen"] for r in rows) == file["amount_fen"], "amount mismatch")
    except UnicodeDecodeError:
        raise QualityError(name, 0, "encoding") from None
    except csv.Error:
        raise QualityError(name, reader.line_num, "csv") from None
    except ValueError as exc:
        raise QualityError(name, line, str(exc)) from None
    return Part(hashlib.sha256(raw).hexdigest(), raw, rows)


def validate(manifest: bytes, uploads: dict[str, bytes], allowed_stores: set[str]) -> Batch:
    try:
        data = read_manifest(manifest)
        check(data["store"] in allowed_stores, "store not authorized")
        check(uploads.keys() <= {f["file"] for f in data["files"]}, "unlisted file")
        check(sum(map(len, uploads.values())) <= MAX_BYTES, "size limit")
    except (UnicodeDecodeError, json.JSONDecodeError, RecursionError):
        raise QualityError("manifest.json", 0, "invalid JSON") from None
    except ValueError as exc:
        raise QualityError("manifest.json", 0, str(exc)) from None
    parts = {}
    missing = []
    for file in data["files"]:
        name = file["file"]
        if name in uploads:
            try:
                parts[name] = parse_part(file, uploads[name], data["start"], data["end"])
            except QualityError as error:
                error.deadline = data["deadline"]
                raise
        else:
            missing.append(name)
    canonical = json.dumps(data, sort_keys=True, separators=(",", ":")).encode()
    return Batch(data, hashlib.sha256(canonical).hexdigest(), parts, tuple(missing))
