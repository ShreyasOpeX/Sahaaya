"""Local assessment payment provider. Each accepted POST commits before any simulated response loss."""
import hashlib
import json
import os
import sqlite3
import time
from contextlib import closing
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import UUID

DATABASE = os.environ.get("PAYMENT_DB", "/data/operations.sqlite3")
TEST_SETTINGS = os.environ.get("PAYMENT_TEST_SETTINGS")
TIMEOUT_DELAY = float(os.environ.get("PAYMENT_AMBIGUOUS_DELAY_SECONDS", "3"))
SCHEMA = """
CREATE TABLE IF NOT EXISTS operation (
    kind TEXT NOT NULL CHECK(kind IN ('charges','refunds')),
    key TEXT NOT NULL,
    original_key TEXT,
    amount INTEGER NOT NULL CHECK(amount > 0),
    currency TEXT NOT NULL CHECK(currency = 'INR'),
    status TEXT NOT NULL CHECK(status IN ('PAID','DECLINED','REFUNDED')),
    PRIMARY KEY(kind,key),
    UNIQUE(original_key),
    CHECK((kind = 'refunds' AND original_key IS NOT NULL AND status = 'REFUNDED')
       OR (kind = 'charges' AND original_key IS NULL AND status IN ('PAID','DECLINED')))
);
"""


class Rejection(Exception):
    def __init__(self, status, code):
        self.status = status
        self.code = code


def connect():
    db = sqlite3.connect(DATABASE, timeout=2)
    db.row_factory = sqlite3.Row
    return db


def choose(kind, key):
    if TEST_SETTINGS and Path(TEST_SETTINGS).is_file():
        override = json.loads(Path(TEST_SETTINGS).read_text()).get(kind)
        if override:
            return override
    bucket = int.from_bytes(hashlib.sha256(key.encode()).digest()[:8], "big") % 100
    if kind == "refunds":
        return "REFUNDED"
    if bucket < 80:
        return "PAID"
    if bucket < 95:
        return "DECLINED"
    return "TIMEOUT_PAID" if bucket < 98 else "TIMEOUT_DECLINED"


def receipt(row):
    return {"key": row["key"], "chargeKey": row["original_key"], "amount": row["amount"],
            "currency": row["currency"], "status": row["status"],
            "reference": row["kind"] + "/" + row["key"]}


def find(db, kind, key):
    return db.execute("SELECT * FROM operation WHERE kind=? AND key=?", (kind, key)).fetchone()


def operate(kind, key, payload):
    amount, currency = payload.get("amount"), payload.get("currency")
    original = payload.get("chargeKey")
    if type(amount) is not int or not 0 < amount < 2**63 or currency != "INR":
        raise Rejection(400, "INVALID_AMOUNT")
    if kind == "refunds":
        original = str(UUID(original))
    elif original is not None:
        raise Rejection(400, "INVALID_CHARGE")

    with closing(connect()) as db, db:
        db.execute("BEGIN IMMEDIATE")
        row = find(db, kind, key)
        if row:
            if (row["amount"], row["currency"], row["original_key"]) != (amount, currency, original):
                raise Rejection(409, "OPERATION_CONFLICT")
            return receipt(row), False
        if kind == "refunds":
            charge = find(db, "charges", original)
            if not charge or charge["status"] != "PAID" or (charge["amount"], charge["currency"]) != (amount, currency):
                raise Rejection(409, "INVALID_REFUND")
            if db.execute("SELECT 1 FROM operation WHERE original_key=?", (original,)).fetchone():
                raise Rejection(409, "ALREADY_REFUNDED")

        outcome = choose(kind, key)
        db.execute("INSERT INTO operation VALUES (?,?,?,?,?,?)",
                   (kind, key, original, amount, currency, outcome.removeprefix("TIMEOUT_")))
        return receipt(find(db, kind, key)), outcome.startswith("TIMEOUT_")


class Handler(BaseHTTPRequestHandler):
    def reply(self, status, data):
        body = json.dumps(data, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def dispatch(self, write):
        try:
            if self.path == "/health" and not write:
                with closing(connect()) as db:
                    db.execute("SELECT 1 FROM operation LIMIT 1")
                self.reply(200, {"status": "UP"})
                return
            parts = self.path.strip("/").split("/")
            if len(parts) != 2 or parts[0] not in ("charges", "refunds"):
                raise Rejection(404, "UNKNOWN_ENDPOINT")
            kind, key = parts[0], str(UUID(parts[1]))
            if write:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 4096:
                    raise Rejection(400, "INVALID_BODY")
                payload = json.loads(self.rfile.read(length))
                if not isinstance(payload, dict):
                    raise Rejection(400, "INVALID_BODY")
                result, delayed = operate(kind, key, payload)
                if delayed:
                    time.sleep(TIMEOUT_DELAY)
                self.reply(200, result)
            else:
                with closing(connect()) as db:
                    row = find(db, kind, key)
                if row is None:
                    raise Rejection(404, "UNKNOWN_KEY")
                self.reply(200, receipt(row))
        except Rejection as error:
            self.reply(error.status, {"code": error.code})
        except (ValueError, TypeError, AttributeError):
            self.reply(400, {"code": "INVALID_REQUEST"})
        except sqlite3.OperationalError:
            self.reply(503, {"status": "UNRESOLVED"})
        except (BrokenPipeError, ConnectionResetError):
            # The client timed out after the operation committed.
            return

    def do_GET(self):
        self.dispatch(False)

    def do_POST(self):
        self.dispatch(True)


if __name__ == "__main__":
    with closing(connect()) as connection:
        connection.execute("PRAGMA journal_mode=WAL")
        connection.executescript(SCHEMA)
    ThreadingHTTPServer(("0.0.0.0", 8090), Handler).serve_forever()
