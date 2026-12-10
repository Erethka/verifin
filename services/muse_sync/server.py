"""Single-owner ledger relay. Run behind the supplied HTTPS reverse proxy."""

import argparse
import hmac
import json
import logging
import os
import re
import sqlite3
import uuid
from contextlib import contextmanager
from datetime import datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

MAX_BODY = 131072
MAX_RECORDS = 50000
PAGE_SIZE = 100
ENTRY_TYPES = ("expense", "income", "transfer")
TEXT_LIMITS = {"category": 80, "merchant": 160, "payment_method": 80, "note": 1000}
ACCOUNT_NAME_LIMIT = 1000
FIELDS = {
    "id", "occurred_at", "type", "amount", "currency", *TEXT_LIMITS,
    "account", "to_account",
}
ENTRY_SCHEMA = {
    "type": "object", "additionalProperties": False,
    "required": ["id", "occurred_at", "type", "amount", "currency"],
    "properties": {
        "id": {"type": "string", "pattern": "^[A-Za-z0-9_-]{1,80}$"},
        "occurred_at": {"type": "string", "format": "date-time"},
        "type": {"type": "string", "enum": list(ENTRY_TYPES)},
        "amount": {"type": "string", "pattern": "^[0-9]{1,9}(\\.[0-9]{1,2})?$"},
        "currency": {"type": "string", "enum": ["CNY"]},
        **{key: {"type": "string", "maxLength": limit} for key, limit in TEXT_LIMITS.items()},
        "account": {"type": "string", "minLength": 1, "maxLength": ACCOUNT_NAME_LIMIT,
                    "description": "Exact VeriFin account name. Required as the source of a transfer."},
        "to_account": {"type": "string", "minLength": 1, "maxLength": ACCOUNT_NAME_LIMIT,
                       "description": "Exact destination account name. Required for transfers only."},
    },
}
BATCH_SCHEMA = {
    "type": "object", "additionalProperties": False, "required": ["entries"],
    "properties": {"entries": {"type": "array", "minItems": 1,
                               "maxItems": PAGE_SIZE, "items": ENTRY_SCHEMA}},
}


class InvalidRequest(Exception):
    pass


def normalize_batch(body):
    if not isinstance(body, dict) or set(body) != {"entries"}:
        raise InvalidRequest("Expected entries array")
    entries = body["entries"]
    if not isinstance(entries, list) or not 1 <= len(entries) <= PAGE_SIZE:
        raise InvalidRequest("Batch must contain 1 to 100 entries")
    normalized = []
    ids = set()
    for item in entries:
        if not isinstance(item, dict) or set(item) - FIELDS:
            raise InvalidRequest("Unknown entry fields")
        if not all(isinstance(value, str) for value in item.values()):
            raise InvalidRequest("Entry values must be strings")
        external_id = item.get("id", "")
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,80}", external_id) or external_id in ids:
            raise InvalidRequest("Invalid or repeated id")
        ids.add(external_id)
        entry_type = item.get("type")
        if entry_type not in ENTRY_TYPES or item.get("currency") != "CNY":
            raise InvalidRequest("Only CNY expenses, income and transfers are supported")
        amount = item.get("amount", "")
        if not re.fullmatch(r"[0-9]{1,9}(\.[0-9]{1,2})?", amount) or Decimal(amount) <= 0:
            raise InvalidRequest("Invalid positive amount")
        occurred_at = item.get("occurred_at", "")
        if len(occurred_at) > 40:
            raise InvalidRequest("Invalid timestamp")
        try:
            stamp = datetime.fromisoformat(occurred_at)
        except ValueError:
            raise InvalidRequest("Invalid timestamp") from None
        if stamp.tzinfo is None:
            raise InvalidRequest("Timestamp must include timezone")
        result = dict(item, amount=f"{Decimal(amount):.2f}", occurred_at=stamp.isoformat())
        for key, limit in TEXT_LIMITS.items():
            value = item.get(key, "").strip()
            if len(value) > limit or any(ord(char) < 32 and char not in "\n\t" for char in value):
                raise InvalidRequest("Invalid text field")
            result[key] = value
        for key in ("account", "to_account"):
            if key in item:
                name = item[key].strip()
                if (not name or len(name) > ACCOUNT_NAME_LIMIT
                        or any(ord(char) < 32 for char in name)):
                    raise InvalidRequest("Invalid account name")
                result[key] = name
        if entry_type == "transfer":
            if ("account" not in result or "to_account" not in result
                    or result["account"] == result["to_account"]):
                raise InvalidRequest("A transfer requires two different accounts")
        elif "to_account" in result:
            raise InvalidRequest("Only transfers have a destination account")
        normalized.append(result)
    return normalized


class LedgerStore:
    def __init__(self, path):
        self.path = path
        with self.connect() as db:
            db.execute("CREATE TABLE IF NOT EXISTS meta (id INTEGER PRIMARY KEY CHECK(id=1), stream TEXT NOT NULL, version INTEGER NOT NULL)")
            db.execute("INSERT OR IGNORE INTO meta VALUES (1, ?, 0)", (uuid.uuid4().hex,))
            db.execute("CREATE TABLE IF NOT EXISTS entries (id TEXT PRIMARY KEY, version INTEGER NOT NULL UNIQUE, payload TEXT NOT NULL)")

    @contextmanager
    def connect(self):
        db = sqlite3.connect(self.path, timeout=10)
        try:
            db.execute("PRAGMA max_page_count=32768")
            with db:
                yield db
        finally:
            db.close()

    def upsert(self, body):
        entries = normalize_batch(body)
        changed = 0
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            version = db.execute("SELECT version FROM meta WHERE id=1").fetchone()[0]
            count = db.execute("SELECT COUNT(*) FROM entries").fetchone()[0]
            for item in entries:
                payload = json.dumps(item, sort_keys=True, ensure_ascii=False)
                existing = db.execute("SELECT payload FROM entries WHERE id=?", (item["id"],)).fetchone()
                if existing and existing[0] == payload:
                    continue
                if not existing:
                    count += 1
                    if count > MAX_RECORDS:
                        raise InvalidRequest("Ledger capacity reached")
                version += 1
                db.execute("INSERT INTO entries VALUES (?, ?, ?) ON CONFLICT(id) DO UPDATE SET version=excluded.version, payload=excluded.payload",
                           (item["id"], version, payload))
                changed += 1
            db.execute("UPDATE meta SET version=? WHERE id=1", (version,))
        return {"accepted": len(entries), "changed": changed}

    def changes(self, cursor):
        with self.connect() as db:
            db.execute("BEGIN")
            stream, version = db.execute("SELECT stream, version FROM meta WHERE id=1").fetchone()
            if cursor < 0 or cursor > version:
                raise InvalidRequest("Invalid cursor")
            rows = db.execute("SELECT version, payload FROM entries WHERE version>? ORDER BY version LIMIT ?",
                              (cursor, PAGE_SIZE + 1)).fetchall()
        page = rows[:PAGE_SIZE]
        return {"stream": stream, "cursor": page[-1][0] if page else version,
                "has_more": len(rows) > PAGE_SIZE,
                "entries": [json.loads(row[1]) for row in page]}


def openapi():
    document = {
        "openapi": "3.0.3", "info": {"title": "VeriFin bill submission", "version": "1.0.0"},
        "components": {"securitySchemes": {"writeToken": {"type": "http", "scheme": "bearer"}}},
        "paths": {"/v1/entries": {"post": {
            "operationId": "submitBills", "summary": "Submit or correct itemized bills using stable IDs",
            "description": "Submit CNY expenses, income or transfers. Reuse each ID for retries and corrections. Daily totals are summaries only.",
            "security": [{"writeToken": []}],
            "requestBody": {"required": True, "content": {"application/json": {"schema": BATCH_SCHEMA}}},
            "responses": {"200": {"description": "Batch committed"}, "400": {"description": "Invalid batch"},
                          "401": {"description": "Invalid credential"}, "403": {"description": "Wrong credential scope"}},
        }}},
    }
    origin = os.environ.get("VERIFIN_PUBLIC_ORIGIN")
    if origin:
        document["servers"] = [{"url": origin}]
    return document


class Handler(BaseHTTPRequestHandler):
    server_version = "VeriFin"
    sys_version = ""

    def setup(self):
        super().setup()
        self.connection.settimeout(15)

    def log_message(self, fmt, *args):
        # Request paths, headers and bodies may contain private data.
        pass

    def reply(self, status, body=None):
        payload = json.dumps(body, ensure_ascii=False).encode() if body is not None else b""
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Connection", "close")
        if status == 401:
            self.send_header("WWW-Authenticate", 'Bearer realm="verifin-bills"')
        if status == 405:
            self.send_header("Allow", "POST")
        self.end_headers()
        self.wfile.write(payload)

    def authorize(self, expected):
        value = self.headers.get("Authorization", "")
        write = hmac.compare_digest(value.encode(), f"Bearer {self.server.write_token}".encode())
        read = hmac.compare_digest(value.encode(), f"Bearer {self.server.read_token}".encode())
        if (expected == "write" and write) or (expected == "read" and read):
            return True
        self.reply(403 if write or read else 401, {"error": "Credential rejected"})
        return False

    def do_GET(self):
        path = urlsplit(self.path)
        try:
            if path.path == "/openapi.json" and not path.query:
                self.reply(200, openapi())
            elif path.path == "/mcp":
                if self.authorize("write"):
                    self.reply(405, {"error": "Use POST for stateless MCP"})
            elif path.path == "/v1/entries" and self.authorize("read"):
                query = parse_qs(path.query, keep_blank_values=True)
                if set(query) - {"cursor"} or len(query.get("cursor", ["0"])) != 1:
                    raise InvalidRequest("Invalid query")
                raw = query.get("cursor", ["0"])[0]
                if not re.fullmatch(r"[0-9]{1,16}", raw):
                    raise InvalidRequest("Invalid cursor")
                self.reply(200, self.server.store.changes(int(raw)))
            elif path.path != "/v1/entries":
                self.reply(404, {"error": "Unknown endpoint"})
        except InvalidRequest as error:
            self.reply(400, {"error": str(error)})
        except Exception:
            logging.error("Bill read failed")
            self.reply(500, {"error": "Storage unavailable"})

    def do_POST(self):
        if self.path not in ("/v1/entries", "/mcp"):
            self.reply(404, {"error": "Unknown endpoint"})
            return
        if not self.authorize("write"):
            return
        try:
            if self.headers.get("Content-Type", "").split(";")[0].strip() != "application/json":
                self.reply(415, {"error": "Expected application/json"})
                return
            raw_length = self.headers.get("Content-Length", "")
            if self.headers.get("Transfer-Encoding") or not re.fullmatch(r"[0-9]{1,8}", raw_length):
                raise InvalidRequest("Expected bounded Content-Length")
            length = int(raw_length)
            if not 0 < length <= MAX_BODY:
                self.reply(413, {"error": "Request too large"})
                return
            body = json.loads(self.rfile.read(length))
            if self.path == "/mcp":
                self.mcp(body)
            else:
                self.reply(200, self.server.store.upsert(body))
        except (InvalidRequest, ValueError, UnicodeError):
            self.reply(400, {"error": "Invalid bill request"})
        except Exception:
            logging.error("Bill submission failed")
            self.reply(500, {"error": "Storage unavailable"})

    def mcp(self, message):
        if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
            raise InvalidRequest("Invalid RPC")
        method = message.get("method")
        request_id = message.get("id")
        if not isinstance(request_id, (str, int)) or isinstance(request_id, bool):
            if isinstance(method, str) and method.startswith("notifications/") and "id" not in message:
                self.reply(202)
                return
            raise InvalidRequest("Invalid RPC id")
        params = message.get("params", {})
        if not isinstance(params, dict):
            raise InvalidRequest("Invalid RPC params")
        response = {"jsonrpc": "2.0", "id": request_id}
        if method == "initialize":
            protocol = params.get("protocolVersion")
            if protocol not in ("2025-03-26", "2025-06-18", "2025-11-25"):
                protocol = "2025-03-26"
            response["result"] = {"protocolVersion": protocol, "capabilities": {"tools": {}},
                                  "serverInfo": {"name": "verifin-bills", "version": "1.0.0"}}
        elif method == "ping":
            response["result"] = {}
        elif method == "tools/list":
            response["result"] = {"tools": [{"name": "submit_bills", "description":
                "Submit individual CNY expenses, income and transfers. Transfers require two different accounts. Reuse stable IDs for retries and corrections. Daily totals are summaries only.",
                "inputSchema": BATCH_SCHEMA,
                "annotations": {"readOnlyHint": False, "destructiveHint": True, "idempotentHint": True, "openWorldHint": False}}]}
        elif method == "tools/call" and params.get("name") == "submit_bills":
            try:
                result = self.server.store.upsert(params.get("arguments"))
                response["result"] = {"content": [{"type": "text", "text": json.dumps(result)}], "isError": False}
            except InvalidRequest as error:
                response["result"] = {"content": [{"type": "text", "text": str(error)}], "isError": True}
        else:
            response["error"] = {"code": -32601, "message": "Unknown method or tool"}
        self.reply(200, response)


def make_server(address, database, write_token, read_token):
    if min(len(write_token), len(read_token)) < 32 or write_token == read_token:
        raise ValueError("Provide distinct credentials of at least 32 characters")
    server = HTTPServer(address, Handler)
    server.store = LedgerStore(database)
    server.write_token = write_token
    server.read_token = read_token
    return server


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18791)
    parser.add_argument("--database", default="/var/lib/verifin-sync/bills.sqlite3")
    args = parser.parse_args()
    credentials = Path(os.environ["CREDENTIALS_DIRECTORY"])
    server = make_server(("127.0.0.1", args.port), args.database,
                         (credentials / "write-token").read_text().strip(),
                         (credentials / "read-token").read_text().strip())
    server.serve_forever()


if __name__ == "__main__":
    main()
