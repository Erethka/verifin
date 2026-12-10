import http.client
import json
import tempfile
import threading
import unittest
from pathlib import Path

from server import InvalidRequest, LedgerStore, MAX_BODY, make_server
from backup import create_backup


def bill(external_id="lunch-20261116", amount="12.5"):
    return {"id": external_id, "occurred_at": "2026-11-16T12:30:00+08:00",
            "type": "expense", "amount": amount, "currency": "CNY",
            "note": "午饭", "payment_method": "Alipay"}


class StoreTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = str(Path(self.temp.name) / "bills.sqlite3")
        self.store = LedgerStore(self.path)

    def test_replay_correction_and_restart(self):
        original = {"entries": [bill()]}
        self.assertEqual(self.store.upsert(original), {"accepted": 1, "changed": 1})
        page = self.store.changes(0)
        self.assertEqual(page["entries"][0]["amount"], "12.50")
        self.assertEqual(self.store.upsert(original)["changed"], 0)
        self.assertEqual(self.store.changes(page["cursor"])["entries"], [])
        self.store.upsert({"entries": [bill(amount="18.9")]})
        correction = self.store.changes(page["cursor"])
        self.assertEqual(correction["entries"][0]["id"], bill()["id"])
        restarted = LedgerStore(self.path).changes(0)
        self.assertEqual(restarted["stream"], page["stream"])
        self.assertEqual(len(restarted["entries"]), 1)
        self.assertEqual(restarted["entries"][0]["amount"], "18.90")

    def test_batch_validation_is_atomic(self):
        transfer = dict(bill(), type="transfer", account="工资收入", to_account="月最大支出")
        for invalid in [bill(amount="0"), bill(amount="NaN"), bill(amount="1.001"),
                        dict(bill(), currency="USD"), dict(bill(), type="transfer"),
                        dict(transfer, to_account=" 工资收入 "), dict(transfer, account=" "),
                        dict(bill(), type="income", to_account="工资收入"),
                        dict(bill(), occurred_at="2026-11-16T12:30:00"),
                        dict(bill(), command="touch /tmp/unwanted"),
                        dict(bill(), note="x" * 1001)]:
            with self.subTest(invalid=invalid):
                with self.assertRaises(InvalidRequest):
                    self.store.upsert({"entries": [bill("valid"), invalid]})
                self.assertEqual(self.store.changes(0)["entries"], [])

    def test_backup_retains_identity_and_seven_daily_snapshots(self):
        directory = Path(self.temp.name) / 'backups'
        directory.mkdir()
        for day in range(1, 9):
            (directory / f'bills-202501{day:02}.sqlite3').touch()
        self.store.upsert({"entries": [bill()]})
        create_backup(Path(self.path), directory)
        snapshots = sorted(directory.glob('bills-????????.sqlite3'))
        self.assertEqual(len(snapshots), 7)
        self.assertEqual(LedgerStore(str(snapshots[-1])).changes(0), self.store.changes(0))

    def test_pagination_catches_updates_to_an_earlier_page(self):
        for first in [0, 100, 200]:
            self.store.upsert({"entries": [bill(str(i)) for i in range(first, first + 100)]})
        first_page = self.store.changes(0)
        self.assertTrue(first_page["has_more"])
        self.store.upsert({"entries": [bill("0", "99.00")]})
        cursor = first_page["cursor"]
        tail = []
        while True:
            page = self.store.changes(cursor)
            tail.extend(page["entries"])
            cursor = page["cursor"]
            if not page["has_more"]:
                break
        self.assertEqual(len(tail), 201)
        self.assertEqual(tail[-1]["id"], "0")
        self.assertEqual(tail[-1]["amount"], "99.00")


class HTTPTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.server = make_server(("127.0.0.1", 0),
                                  str(Path(self.temp.name) / "bills.sqlite3"), "w" * 43, "r" * 43)
        thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)

    def request(self, method, path, body=None, token=None, extra_headers=None):
        connection = http.client.HTTPConnection(*self.server.server_address, timeout=3)
        self.addCleanup(connection.close)
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        headers.update(extra_headers or {})
        connection.request(method, path, json.dumps(body) if body is not None else None, headers)
        response = connection.getresponse()
        payload = response.read()
        return response.status, json.loads(payload) if payload else None

    def test_scope_and_unknown_paths(self):
        self.assertEqual(self.request("GET", "/v1/entries")[0], 401)
        self.assertEqual(self.request("GET", "/v1/entries", token="w" * 43)[0], 403)
        self.assertEqual(self.request("POST", "/v1/entries", {"entries": [bill()]}, "r" * 43)[0], 403)
        self.assertEqual(self.request("POST", "/v1/entries", {"entries": [bill()]}, "w" * 43)[0], 200)
        self.assertEqual(self.request("GET", "/v1/entries", token="r" * 43)[1]["entries"][0]["amount"], "12.50")
        self.assertEqual(self.request("POST", "/admin", {}, "w" * 43)[0], 404)
        self.assertEqual(self.request("GET", "/v1/entries?cursor=bad", token="r" * 43)[0], 400)
        self.assertEqual(self.request("GET", "/mcp", token="w" * 43)[0], 405)
        self.assertEqual(self.request("GET", "/mcp", token="r" * 43)[0], 403)

    def test_request_limits(self):
        self.assertEqual(self.request("POST", "/v1/entries", token="w" * 43,
                                      extra_headers={"Content-Length": str(MAX_BODY + 1)})[0], 413)
        self.assertEqual(self.request("POST", "/v1/entries", {}, "w" * 43,
                                      {"Content-Type": "text/plain"})[0], 415)

    def test_mcp_exposes_only_bill_submission(self):
        def rpc(method, params=None):
            return self.request("POST", "/mcp", {"jsonrpc": "2.0", "id": 1,
                                                   "method": method, "params": params or {}}, "w" * 43)[1]
        self.assertIn("tools", rpc("initialize", {"protocolVersion": "2025-03-26"})["result"]["capabilities"])
        tools = rpc("tools/list")["result"]["tools"]
        self.assertEqual([tool["name"] for tool in tools], ["submit_bills"])
        fields = tools[0]["inputSchema"]["properties"]["entries"]["items"]["properties"]
        self.assertIn("transfer", fields["type"]["enum"])
        self.assertIn("to_account", fields)
        salary = dict(bill("salary", "8000"), type="income", account="工资收入")
        transfer = dict(bill("month", "4000"), type="transfer",
                        account=" 工资收入 ", to_account="月最大支出")
        args = {"name": "submit_bills", "arguments": {"entries": [bill(), salary, transfer]}}
        self.assertFalse(rpc("tools/call", args)["result"]["isError"])
        self.assertEqual(json.loads(rpc("tools/call", args)["result"]["content"][0]["text"])["changed"], 0)
        rows = self.request("GET", "/v1/entries", token="r" * 43)[1]["entries"]
        self.assertNotIn("account", rows[0])
        self.assertEqual(rows[1]["account"], "工资收入")
        self.assertEqual(rows[2]["account"], "工资收入")
        self.assertEqual(rows[2]["to_account"], "月最大支出")
        self.assertIn("error", rpc("tools/call", {"name": "execute_command"}))
        document = self.request("GET", "/openapi.json")[1]
        self.assertEqual(list(document["paths"]["/v1/entries"]), ["post"])


if __name__ == "__main__":
    unittest.main()
