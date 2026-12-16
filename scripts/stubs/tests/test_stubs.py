"""Self-tests for the vendor stubs (QA1-I). Run: python3 -m unittest discover -s scripts/stubs/tests"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE))

import _stubcore as core  # noqa: E402
import ga_mp_stub  # noqa: E402
import razorpay_stub  # noqa: E402
import sms_stub  # noqa: E402

LOG_DIR = tempfile.mkdtemp(prefix="nivas-stub-test-")


def call(base, method, path, body=None, form=None, auth=None, headers=None, timeout=10):
    h = dict(headers or {})
    data = None
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        h["Content-Type"] = "application/x-www-form-urlencoded"
    elif body is not None:
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if auth:
        h["Authorization"] = "Basic " + base64.b64encode(f"{auth[0]}:{auth[1]}".encode()).decode()
    req = urllib.request.Request(base + path, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw, status = r.read(), r.status
    except urllib.error.HTTPError as e:
        raw, status = e.read(), e.code
    try:
        return status, json.loads(raw) if raw else None
    except json.JSONDecodeError:
        return status, raw.decode()


class Receiver:
    """A tiny HTTP receiver standing in for the gateway (webhooks, SMS status callbacks)."""

    def __init__(self, status=200):
        self.got: list[dict] = []
        outer = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_POST(self):
                raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
                outer.got.append({"path": self.path, "headers": dict(self.headers), "raw": raw})
                self.send_response(status)
                self.send_header("Content-Length", "0")
                self.end_headers()

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), H)
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.srv.server_address[1]}"

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


class StubCase(unittest.TestCase):
    module = None

    @classmethod
    def setUpClass(cls):
        cls.srv, cls.st = cls.module.serve("127.0.0.1", 0, LOG_DIR)
        core.start_in_thread(cls.srv)
        cls.base = f"http://127.0.0.1:{cls.srv.server_address[1]}"

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        cls.srv.server_close()

    def setUp(self):
        self.assertEqual(call(self.base, "POST", "/__reset")[0], 204)

    def log_text(self):
        return Path(LOG_DIR, f"{self.st.name}.log").read_text()


class RazorpayStubTest(StubCase):
    module = razorpay_stub
    AUTH = (razorpay_stub.DEV_KEY_ID, razorpay_stub.DEV_KEY_SECRET)

    def order(self, amount=49900):
        s, o = call(self.base, "POST", "/v1/orders", {"amount": amount, "currency": "INR", "receipt": "qa1-r1",
                                                      "notes": {"orderId": "qa1-order"}}, auth=self.AUTH)
        self.assertEqual(s, 200, o)
        return o

    def test_order_lifecycle_and_reconciliation(self):
        o = self.order()
        self.assertRegex(o["id"], r"^order_[A-Za-z0-9]{14}$")
        self.assertEqual((o["status"], o["amount"], o["amount_due"]), ("created", 49900, 49900))
        self.assertEqual(call(self.base, "GET", f"/v1/orders/{o['id']}", auth=self.AUTH)[1]["id"], o["id"])
        s, paid = call(self.base, "POST", "/__pay", {"orderId": o["id"]})
        self.assertEqual(s, 200)
        pay, chk = paid["payment"], paid["checkout"]
        self.assertEqual((pay["status"], pay["amount"], pay["captured"]), ("captured", 49900, True))
        want = hmac.new(razorpay_stub.DEV_KEY_SECRET.encode(), f"{o['id']}|{pay['id']}".encode(),
                        hashlib.sha256).hexdigest()
        self.assertEqual(chk["razorpay_signature"], want)
        s, coll = call(self.base, "GET", f"/v1/orders/{o['id']}/payments", auth=self.AUTH)
        self.assertEqual((s, coll["entity"], coll["count"]), (200, "collection", 1))
        self.assertEqual(call(self.base, "GET", f"/v1/orders/{o['id']}", auth=self.AUTH)[1]["status"], "paid")

    def test_refund_is_listed_and_capped(self):
        o = self.order(19900)
        pay = call(self.base, "POST", "/__pay", {"orderId": o["id"]})[1]["payment"]
        s, rf = call(self.base, "POST", f"/v1/payments/{pay['id']}/refund",
                     {"notes": {"reference": "qa1-refund-1"}}, auth=self.AUTH)
        self.assertEqual((s, rf["status"], rf["amount"]), (200, "processed", 19900))
        s, lst = call(self.base, "GET", f"/v1/payments/{pay['id']}/refunds", auth=self.AUTH)
        self.assertEqual(lst["items"][0]["notes"]["reference"], "qa1-refund-1")
        s, err = call(self.base, "POST", f"/v1/payments/{pay['id']}/refund", {"amount": 100}, auth=self.AUTH)
        self.assertEqual(s, 400)
        self.assertEqual(err["error"]["code"], "BAD_REQUEST_ERROR")

    def test_auth_and_validation(self):
        self.assertEqual(call(self.base, "POST", "/v1/orders", {"amount": 100})[0], 401)
        self.assertEqual(call(self.base, "POST", "/v1/orders", {"amount": 100}, auth=("rzp_test_x", "nope"))[0], 401)
        s, e = call(self.base, "POST", "/v1/orders", {"amount": 99, "currency": "INR"}, auth=self.AUTH)
        self.assertEqual((s, e["error"]["field"]), (400, "amount"))
        self.assertEqual(call(self.base, "GET", "/v1/orders/order_missing", auth=self.AUTH)[0], 400)

    def test_modes_switch_at_runtime(self):
        self.assertEqual(call(self.base, "POST", "/__mode", {"mode": "5xx"})[0], 200)
        s, e = call(self.base, "POST", "/v1/orders", {"amount": 100, "currency": "INR"}, auth=self.AUTH)
        self.assertEqual((s, e["error"]["code"]), (500, "SERVER_ERROR"))
        self.assertEqual(call(self.base, "POST", "/__mode", {"mode": "slow", "delaySeconds": 0.4})[0], 200)
        t0 = time.monotonic()
        self.assertEqual(call(self.base, "POST", "/v1/orders", {"amount": 100}, auth=self.AUTH)[0], 200)
        self.assertGreaterEqual(time.monotonic() - t0, 0.35)
        self.assertEqual(call(self.base, "POST", "/__mode", {"mode": "nonsense"})[0], 400)
        self.assertEqual(call(self.base, "GET", "/__mode")[1]["mode"], "slow")

    def test_webhooks_signed_replayed_bad_and_mismatched(self):
        rx = Receiver()
        try:
            o = self.order(49900)
            s, out = call(self.base, "POST", "/__pay", {"orderId": o["id"], "webhook": {"url": rx.url + "/hook",
                                                                                         "replay": True}})
            self.assertEqual([w["status"] for w in out["webhooks"]], [200, 200])
            a, b = rx.got
            self.assertEqual(a["raw"], b["raw"])
            self.assertEqual(a["headers"]["X-Razorpay-Event-Id"], b["headers"]["X-Razorpay-Event-Id"])
            want = hmac.new(razorpay_stub.DEV_WEBHOOK_SECRET.encode(), a["raw"], hashlib.sha256).hexdigest()
            self.assertEqual(a["headers"]["X-Razorpay-Signature"], want)
            ev = json.loads(a["raw"])
            self.assertEqual((ev["event"], ev["payload"]["payment"]["entity"]["order_id"]),
                             ("payment.captured", o["id"]))
            rx.got.clear()
            call(self.base, "POST", "/__webhook", {"orderId": o["id"], "url": rx.url, "badSignature": True,
                                                   "amountMismatch": True, "event": "order.paid"})
            ev = json.loads(rx.got[0]["raw"])
            self.assertNotEqual(rx.got[0]["headers"]["X-Razorpay-Signature"],
                                hmac.new(razorpay_stub.DEV_WEBHOOK_SECRET.encode(), rx.got[0]["raw"],
                                         hashlib.sha256).hexdigest())
            self.assertEqual(ev["payload"]["payment"]["entity"]["amount"], 49800)
            self.assertEqual(ev["contains"], ["payment", "order"])
            rx.got.clear()
            fo = self.order(9900)
            call(self.base, "POST", "/__pay", {"orderId": fo["id"], "status": "failed",
                                               "errorReason": "payment_cancelled", "webhook": {"url": rx.url}})
            fe = json.loads(rx.got[0]["raw"])
            self.assertEqual(fe["event"], "payment.failed")
            self.assertEqual(fe["payload"]["payment"]["entity"]["error_reason"], "payment_cancelled")
        finally:
            rx.close()

    def test_cli_webhook_sender(self):
        rx = Receiver(status=401)
        try:
            r = subprocess.run([sys.executable, str(HERE / "razorpay_stub.py"), "webhook", "--url", rx.url,
                                "--order", "order_QA1Cli0000001", "--amount-paise", "49900", "--bad-signature"],
                               capture_output=True, text=True, timeout=30)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertEqual(json.loads(r.stdout)["deliveries"][0]["status"], 401)
            self.assertEqual(len(rx.got), 1)
        finally:
            rx.close()

    def test_log_has_no_secret(self):
        self.order()
        text = self.log_text()
        self.assertNotIn(razorpay_stub.DEV_KEY_SECRET, text)
        self.assertNotIn(razorpay_stub.DEV_WEBHOOK_SECRET, text)


class SmsStubTest(StubCase):
    module = sms_stub
    PATH = "/v1/Accounts/qa1-dev-sid/Sms/send.json"
    FORM = {"From": "NIVASI", "To": "+919000000004", "Body": "123456 is your Nivas sign-in code.",
            "DltEntityId": "1101000000000000001", "DltTemplateId": "1107000000000000001",
            "StatusCallback": "http://127.0.0.1:1/api/v1/notifications/sms/status?t=v1.abc.def"}
    AUTH = ("dev-only-key", "dev-only-token")

    def test_accepts_and_records_exotel_request(self):
        s, b = call(self.base, "POST", self.PATH, form=self.FORM, auth=self.AUTH)
        self.assertEqual(s, 200, b)
        self.assertEqual((b["SMSMessage"]["Status"], b["SMSMessage"]["DltTemplateId"]),
                         ("queued", "1107000000000000001"))
        rows = call(self.base, "GET", "/__requests?to=9000000004")[1]
        self.assertEqual(len(rows), 1)
        self.assertEqual((rows[0]["dltTemplateId"], rows[0]["to"], rows[0]["authUser"]),
                         ("1107000000000000001", "+919000000004", "dev-only-key"))
        self.assertNotIn("dev-only-token", json.dumps(rows))
        text = self.log_text()
        self.assertNotIn("9000000004", text)
        self.assertIn("XXXXXXXX0004", text)
        self.assertNotIn("dev-only-token", text)

    def test_refusals(self):
        self.assertEqual(call(self.base, "POST", self.PATH, form=self.FORM)[0], 401)
        no_tpl = {k: v for k, v in self.FORM.items() if k != "DltTemplateId"}
        s, b = call(self.base, "POST", self.PATH, form=no_tpl, auth=self.AUTH)
        self.assertEqual((s, b["RestException"]["Status"]), (400, 400))
        s, b = call(self.base, "POST", self.PATH, form={**self.FORM, "To": "+15550000000"}, auth=self.AUTH)
        self.assertEqual(s, 400)

    def test_modes(self):
        for mode, want in (("5xx", 503), ("unknown_template", 400), ("ok", 200)):
            self.assertEqual(call(self.base, "POST", "/__mode", {"mode": mode})[0], 200)
            self.assertEqual(call(self.base, "POST", self.PATH, form=self.FORM, auth=self.AUTH)[0], want, mode)
        call(self.base, "POST", "/__mode", {"mode": "slow", "delaySeconds": 0.4})
        t0 = time.monotonic()
        self.assertEqual(call(self.base, "POST", self.PATH, form=self.FORM, auth=self.AUTH)[0], 200)
        self.assertGreaterEqual(time.monotonic() - t0, 0.35)

    def test_registered_templates_option(self):
        call(self.base, "POST", "/__mode", {"mode": "ok", "templates": ["1107000000000000009"]})
        s, b = call(self.base, "POST", self.PATH, form=self.FORM, auth=self.AUTH)
        self.assertEqual((s, b["RestException"]["Code"]), (400, 21614))

    def test_status_callback(self):
        rx = Receiver(status=204)
        try:
            form = {**self.FORM, "StatusCallback": rx.url + "/api/v1/notifications/sms/status?t=v1.a.b"}
            sid = call(self.base, "POST", self.PATH, form=form, auth=self.AUTH)[1]["SMSMessage"]["Sid"]
            s, b = call(self.base, "POST", "/__callback", {"sid": sid, "status": "failed-dnd"})
            self.assertEqual((s, b["callbackStatus"]), (200, 204))
            got = urllib.parse.parse_qs(rx.got[0]["raw"].decode())
            self.assertEqual((got["SmsSid"][0], got["Status"][0]), (sid, "failed-dnd"))
            self.assertIn("t=v1.a.b", rx.got[0]["path"])
        finally:
            rx.close()


class GaMpStubTest(StubCase):
    module = ga_mp_stub
    PURCHASE = {"client_id": "123.456", "events": [{"name": "purchase", "params": {
        "transaction_id": "qa1-order-1", "value": 499, "currency": "INR",
        "items": [{"item_id": "BOOST_SEARCH", "item_name": "Top of search", "price": 499, "quantity": 1}]}}]}
    Q = "?measurement_id=G-QA1STUB&api_secret=dev-only-ga-secret"

    def test_collect_records_without_secret(self):
        self.assertEqual(call(self.base, "POST", "/mp/collect" + self.Q, self.PURCHASE)[0], 204)
        rows = call(self.base, "GET", "/__events?name=purchase")[1]
        self.assertEqual(len(rows), 1)
        self.assertEqual((rows[0]["params"]["transaction_id"], rows[0]["valid"], rows[0]["apiSecretPresent"]),
                         ("qa1-order-1", True, True))
        self.assertNotIn("dev-only-ga-secret", json.dumps(rows))
        self.assertNotIn("dev-only-ga-secret", self.log_text())

    def test_debug_validation(self):
        bad = {"events": [{"name": "ga_purchase", "params": {}}, {"name": "purchase", "params": {"value": "x"}}]}
        s, b = call(self.base, "POST", "/debug/mp/collect?measurement_id=G-QA1STUB", bad)
        self.assertEqual(s, 200)
        codes = {(m["fieldPath"], m["validationCode"]) for m in b["validationMessages"]}
        self.assertIn(("api_secret", "VALUE_REQUIRED"), codes)
        self.assertIn(("client_id", "VALUE_REQUIRED"), codes)
        self.assertIn(("events[0].name", "NAME_RESERVED"), codes)
        self.assertIn(("events[1].params.transaction_id", "VALUE_REQUIRED"), codes)
        self.assertEqual(call(self.base, "POST", "/debug/mp/collect" + self.Q, self.PURCHASE)[1],
                         {"validationMessages": []})

    def test_modes(self):
        call(self.base, "POST", "/__mode", {"mode": "5xx"})
        self.assertEqual(call(self.base, "POST", "/mp/collect" + self.Q, self.PURCHASE)[0], 500)
        self.assertEqual(len(call(self.base, "GET", "/__events")[1]), 1)


class CoreTest(unittest.TestCase):
    def test_mask_phone(self):
        self.assertEqual(core.mask_phone("to=+919876543210 x"), "to=+XXXXXXXX3210 x")
        self.assertEqual(core.mask_phone("09876543210"), "XXXXXXX3210")
        self.assertEqual(core.mask_phone("amount=49900"), "amount=49900")

    def test_one_command_start(self):
        """Each stub starts with one command on its port (here port 0 = free) and answers /__health."""
        for script in ("razorpay_stub.py", "sms_stub.py", "ga_mp_stub.py"):
            p = subprocess.Popen([sys.executable, str(HERE / script), "--port", "0", "--log-dir", LOG_DIR],
                                 stdout=subprocess.PIPE, text=True)
            try:
                line = p.stdout.readline()
                url = line.split(" on ")[1].split(" ")[0]
                s, b = call(url, "GET", "/__health")
                self.assertEqual((s, b["mode"]), (200, "ok"), script)
            finally:
                p.terminate()
                p.wait(10)
                p.stdout.close()


class BindAddress(unittest.TestCase):
    """Review Q1-W1-5/6: loopback by default, $NIVAS_STUB_HOST for compose, a warning off loopback."""

    def test_default_is_loopback_unless_set(self):
        import os
        from unittest import mock
        with mock.patch.dict(os.environ, {"NIVAS_STUB_HOST": ""}):
            self.assertEqual(core.default_host(), "127.0.0.1")
        with mock.patch.dict(os.environ, {"NIVAS_STUB_HOST": "0.0.0.0"}):
            self.assertEqual(core.default_host(), "0.0.0.0")

    def test_warns_only_off_loopback(self):
        import contextlib
        import io
        for host, warns in [("127.0.0.1", False), ("::1", False), ("localhost", False), ("0.0.0.0", True),
                            ("172.17.0.1", True), ("host.docker.internal", True)]:
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                core.warn_if_exposed(host)
            self.assertEqual("WARNING" in err.getvalue(), warns, host)


if __name__ == "__main__":
    unittest.main()
