#!/usr/bin/env python3
"""Razorpay-shaped payment gateway stub (QA1-I; contract: backlog §3.14, tech-design §A5.3). Port 9109.

    python3 scripts/stubs/razorpay_stub.py                      # serve on 127.0.0.1:9109
    python3 scripts/stubs/razorpay_stub.py webhook --url http://localhost:8080/api/v1/payments/webhook \\
        --order order_ABC --amount-paise 49900 [--event payment.captured] [--bad-signature] [--replay] \\
        [--amount-mismatch]                                     # send one signed webhook, no server needed

Vendor API (HTTP Basic key_id:key_secret, as the adapter sends it):
    POST /v1/orders                     {amount (paise), currency "INR", receipt, notes}  -> order "created"
    GET  /v1/orders/{id}                order
    GET  /v1/orders/{id}/payments       {"entity":"collection","count","items":[payment]}   (reconciliation)
    GET  /v1/payments/{id}              payment
    POST /v1/payments/{id}/refund       {amount?, notes?}  -> refund "processed" (amount defaults to the rest)
    GET  /v1/payments/{id}/refunds      collection (the adapter checks notes.reference before refunding)

Test controls (no auth):
    POST /__pay  {"orderId", "status": "captured"|"failed", "amountPaise"?, "method"?, "errorReason"?,
                  "webhook"?: {"url", "event"?, "badSignature"?, "replay"?, "amountMismatch"?}}
                 -> {"payment", "checkout": {razorpay_order_id, razorpay_payment_id, razorpay_signature},
                     "webhooks": [{"status", "eventId"}]}
    POST /__webhook {"paymentId" | "orderId", "url", "event"?, "badSignature"?, "replay"?, "amountMismatch"?}
    POST /__mode {"mode": "ok" | "5xx" | "slow", "delaySeconds"?: 8}    (vendor API only; controls always answer)

Signatures (Razorpay's scheme): webhook X-Razorpay-Signature = hex HMAC-SHA256(webhook secret, raw body), with
X-Razorpay-Event-Id; checkout signature = hex HMAC-SHA256(key secret, order_id + "|" + payment_id).
Secrets: NIVAS_RAZORPAY_KEY_ID / NIVAS_RAZORPAY_KEY_SECRET / NIVAS_RAZORPAY_WEBHOOK_SECRET, else the dev-only
defaults below (DEC-29), which the production guard refuses. Never a real key.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import secrets
import string
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import _stubcore as core  # noqa: E402

NAME = "razorpay"
PORT = 9109
MODES = ("ok", "5xx", "slow")
DEV_KEY_ID = "rzp_test_devonlystub01"
DEV_KEY_SECRET = "dev-only-razorpay-key-secret-change-me"
DEV_WEBHOOK_SECRET = "dev-only-razorpay-webhook-secret-change-me"
ACCOUNT_ID = "acc_DevOnlyStub001"
EVENTS = ("payment.captured", "payment.failed", "order.paid", "payment.authorized")
_ALNUM = string.ascii_letters + string.digits


def new_id(prefix: str) -> str:
    return prefix + "".join(secrets.choice(_ALNUM) for _ in range(14))


def key_id() -> str:
    return os.environ.get("NIVAS_RAZORPAY_KEY_ID") or DEV_KEY_ID


def key_secret() -> str:
    return os.environ.get("NIVAS_RAZORPAY_KEY_SECRET") or DEV_KEY_SECRET


def webhook_secret() -> str:
    return os.environ.get("NIVAS_RAZORPAY_WEBHOOK_SECRET") or DEV_WEBHOOK_SECRET


def checkout_signature(order_id: str, payment_id: str, secret: str | None = None) -> str:
    return hmac.new((secret or key_secret()).encode(), f"{order_id}|{payment_id}".encode(),
                    hashlib.sha256).hexdigest()


def webhook_signature(raw: bytes, secret: str | None = None) -> str:
    return hmac.new((secret or webhook_secret()).encode(), raw, hashlib.sha256).hexdigest()


def error_body(code: str, description: str, field: str | None = None, reason: str = "NA") -> dict:
    return {"error": {"code": code, "description": description, "source": "NA", "step": "NA", "reason": reason,
                      "metadata": {}, **({"field": field} if field else {})}}


def make_order(amount: int, currency: str, receipt: str | None, notes: dict | None) -> dict:
    return {"id": new_id("order_"), "entity": "order", "amount": amount, "amount_paid": 0, "amount_due": amount,
            "currency": currency, "receipt": receipt, "offer_id": None, "status": "created", "attempts": 0,
            "notes": notes or {}, "created_at": int(time.time())}


def make_payment(order: dict, status: str, amount: int | None = None, method: str = "upi",
                 error_reason: str | None = None) -> dict:
    amt = order["amount"] if amount is None else amount
    failed = status == "failed"
    return {"id": new_id("pay_"), "entity": "payment", "amount": amt, "currency": order["currency"],
            "status": status, "order_id": order["id"], "invoice_id": None, "international": False,
            "method": method, "amount_refunded": 0, "refund_status": None, "captured": status == "captured",
            "description": None, "card_id": None, "bank": None, "wallet": None,
            "vpa": "success@razorpay" if method == "upi" else None,
            "email": "void@razorpay.com", "contact": "+919000090000", "notes": order.get("notes") or {},
            "fee": None, "tax": None,
            "error_code": "BAD_REQUEST_ERROR" if failed else None,
            "error_description": "Payment failed" if failed else None,
            "error_source": "customer" if failed else None, "error_step": "payment_authorization" if failed else None,
            "error_reason": (error_reason or "payment_failed") if failed else None,
            "acquirer_data": {}, "created_at": int(time.time())}


def webhook_event(event: str, payment: dict, order: dict | None) -> dict:
    payload: dict = {"payment": {"entity": payment}}
    contains = ["payment"]
    if event == "order.paid" and order is not None:
        payload["order"] = {"entity": order}
        contains.append("order")
    return {"entity": "event", "account_id": ACCOUNT_ID, "event": event, "contains": contains,
            "payload": payload, "created_at": int(time.time())}


def send_webhook(url: str, event_body: dict, *, bad_signature: bool = False, replay: bool = False,
                 event_id: str | None = None, secret: str | None = None, timeout: float = 10.0) -> list[dict]:
    """POST one (or with replay, the identical delivery twice) signed webhook. Returns [{status, eventId}]."""
    raw = json.dumps(event_body, separators=(",", ":")).encode()
    sig = webhook_signature(raw, "not-the-webhook-secret" if bad_signature else secret)
    eid = event_id or new_id("evt_")
    results = []
    for _ in range(2 if replay else 1):
        req = urllib.request.Request(url, data=raw, method="POST", headers={
            "Content-Type": "application/json", "X-Razorpay-Signature": sig, "X-Razorpay-Event-Id": eid,
            "User-Agent": "Razorpay-Webhook/v1"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                status = r.status
        except urllib.error.HTTPError as e:
            status = e.code
        except (urllib.error.URLError, OSError) as e:
            status = f"error: {e}"
        results.append({"status": status, "eventId": eid})
    return results


class RazorpayHandler(core.StubHandler):
    # -- state helpers
    def _orders(self) -> dict:
        return self.state.data.setdefault("orders", {})

    def _payments(self) -> dict:
        return self.state.data.setdefault("payments", {})

    def _refunds(self) -> dict:
        return self.state.data.setdefault("refunds", {})

    def _authorised(self) -> bool:
        cred = self.basic_auth()
        return cred is not None and cred == (key_id(), key_secret())

    # -- vendor API
    def route(self, p: str, raw: bytes):
        st = self.state
        cred = self.basic_auth()
        st.record({"method": self.command, "path": p, "keyId": cred[0] if cred else None,
                   "body": self.json_body(raw) if raw else None})
        if not p.startswith("/v1/"):
            return self.send(404, error_body("BAD_REQUEST_ERROR", "The requested URL was not found on the server."))
        if not self._authorised():
            return self.send(401, error_body("BAD_REQUEST_ERROR", "Authentication failed"))
        self.apply_delay()
        if st.mode == "5xx":
            return self.send(500, error_body("SERVER_ERROR", "The server encountered an error. The incident has "
                                                             "been reported to admins"))
        parts = p.strip("/").split("/")  # v1, orders|payments, id, sub
        with st.lock:
            if parts == ["v1", "orders"] and self.command == "POST":
                return self._create_order(raw)
            if len(parts) >= 3 and parts[1] == "orders" and self.command == "GET":
                order = self._orders().get(parts[2])
                if order is None:
                    return self.send(400, error_body("BAD_REQUEST_ERROR", "The id provided does not exist"))
                if len(parts) == 3:
                    return self.send(200, order)
                if parts[3:] == ["payments"]:
                    items = [pm for pm in self._payments().values() if pm["order_id"] == order["id"]]
                    return self.send(200, {"entity": "collection", "count": len(items), "items": items})
            if len(parts) >= 3 and parts[1] == "payments":
                pay = self._payments().get(parts[2])
                if pay is None:
                    return self.send(400, error_body("BAD_REQUEST_ERROR", "The id provided does not exist"))
                if len(parts) == 3 and self.command == "GET":
                    return self.send(200, pay)
                if parts[3:] == ["refund"] and self.command == "POST":
                    return self._refund(pay, raw)
                if parts[3:] == ["refunds"] and self.command == "GET":
                    items = [r for r in self._refunds().values() if r["payment_id"] == pay["id"]]
                    return self.send(200, {"entity": "collection", "count": len(items), "items": items})
        return self.send(400, error_body("BAD_REQUEST_ERROR", "The requested URL was not found on the server."))

    def _create_order(self, raw: bytes):
        body = self.json_body(raw)
        if not isinstance(body, dict):
            return self.send(400, error_body("BAD_REQUEST_ERROR", "The request body is not valid JSON"))
        amount = body.get("amount")
        if not isinstance(amount, int) or isinstance(amount, bool) or amount < 100:
            return self.send(400, error_body("BAD_REQUEST_ERROR", "The amount must be atleast INR 1.00",
                                             field="amount"))
        currency = body.get("currency", "INR")
        if currency != "INR":
            return self.send(400, error_body("BAD_REQUEST_ERROR", "Currency is not supported", field="currency"))
        receipt = body.get("receipt")
        if receipt is not None and (not isinstance(receipt, str) or len(receipt) > 40):
            return self.send(400, error_body("BAD_REQUEST_ERROR", "receipt: the length must be no more than 40.",
                                             field="receipt"))
        notes = body.get("notes") or {}
        if not isinstance(notes, dict) or len(notes) > 15:
            return self.send(400, error_body("BAD_REQUEST_ERROR", "notes: invalid", field="notes"))
        order = make_order(amount, currency, receipt, notes)
        self._orders()[order["id"]] = order
        self.state.log(f"order {order['id']} amount={amount} receipt={receipt}")
        return self.send(200, order)

    def _refund(self, pay: dict, raw: bytes):
        body = self.json_body(raw)
        if not isinstance(body, dict):
            return self.send(400, error_body("BAD_REQUEST_ERROR", "The request body is not valid JSON"))
        if pay["status"] not in ("captured", "refunded"):
            return self.send(400, error_body("BAD_REQUEST_ERROR", "The payment has not been captured"))
        left = pay["amount"] - pay["amount_refunded"]
        amount = body.get("amount", left)
        if not isinstance(amount, int) or amount < 100 or amount > left:
            return self.send(400, error_body("BAD_REQUEST_ERROR",
                                             "The refund amount provided is greater than amount captured",
                                             field="amount"))
        refund = {"id": new_id("rfnd_"), "entity": "refund", "amount": amount, "currency": pay["currency"],
                  "payment_id": pay["id"], "notes": body.get("notes") or {}, "receipt": body.get("receipt"),
                  "acquirer_data": {"arn": None}, "created_at": int(time.time()), "batch_id": None,
                  "status": "processed", "speed_processed": "normal", "speed_requested": body.get("speed", "normal")}
        self._refunds()[refund["id"]] = refund
        pay["amount_refunded"] += amount
        pay["refund_status"] = "full" if pay["amount_refunded"] == pay["amount"] else "partial"
        if pay["refund_status"] == "full":
            pay["status"] = "refunded"
        self.state.log(f"refund {refund['id']} payment={pay['id']} amount={amount}")
        return self.send(200, refund)

    # -- test controls
    def extra_control(self, p: str, raw: bytes):
        if self.command != "POST" or p not in ("/__pay", "/__webhook"):
            return super().extra_control(p, raw)
        body = self.json_body(raw)
        if not isinstance(body, dict):
            return self.send(400, {"error": "body must be a JSON object"})
        with self.state.lock:
            if p == "/__pay":
                order = self._orders().get(body.get("orderId") or "")
                if order is None:
                    return self.send(404, {"error": f"no order {body.get('orderId')!r} on this stub"})
                status = body.get("status", "captured")
                if status not in ("captured", "failed", "authorized"):
                    return self.send(400, {"error": "status must be captured, failed or authorized"})
                pay = make_payment(order, status, body.get("amountPaise"), body.get("method", "upi"),
                                   body.get("errorReason"))
                self._payments()[pay["id"]] = pay
                order["attempts"] += 1
                if status == "captured":
                    order["amount_paid"] = pay["amount"]
                    order["amount_due"] = max(0, order["amount"] - pay["amount"])
                    order["status"] = "paid" if order["amount_due"] == 0 else "attempted"
                else:
                    order["status"] = "attempted"
                self.state.log(f"payment {pay['id']} order={order['id']} status={status} amount={pay['amount']}")
                out = {"payment": pay, "checkout": {"razorpay_order_id": order["id"],
                                                    "razorpay_payment_id": pay["id"],
                                                    "razorpay_signature": checkout_signature(order["id"], pay["id"])}}
                hook = body.get("webhook")
            else:
                pay = self._payments().get(body.get("paymentId") or "")
                if pay is None and body.get("orderId"):
                    pays = [x for x in self._payments().values() if x["order_id"] == body["orderId"]]
                    pay = pays[-1] if pays else None
                if pay is None:
                    return self.send(404, {"error": "no such payment on this stub (pay the order first)"})
                order = self._orders().get(pay["order_id"])
                out = {"payment": pay}
                hook = body
        if hook:
            out["webhooks"] = self._send_hook(hook, pay, order)
        return self.send(200, out)

    def _send_hook(self, hook: dict, pay: dict, order: dict | None) -> list[dict]:
        url = hook.get("url")
        if not url:
            return [{"status": "error: webhook.url missing"}]
        event = hook.get("event") or {"captured": "payment.captured", "failed": "payment.failed",
                                      "authorized": "payment.authorized"}[pay["status"] if pay["status"] in (
                                          "captured", "failed", "authorized") else "captured"]
        p = dict(pay)
        if hook.get("amountMismatch"):
            p["amount"] = max(100, pay["amount"] - 100)
        res = send_webhook(url, webhook_event(event, p, order), bad_signature=bool(hook.get("badSignature")),
                           replay=bool(hook.get("replay")))
        self.state.log(f"webhook {event} payment={pay['id']} -> {[r['status'] for r in res]}"
                       f"{' bad-signature' if hook.get('badSignature') else ''}"
                       f"{' replay' if hook.get('replay') else ''}{' amount-mismatch' if hook.get('amountMismatch') else ''}")
        return res


def state() -> core.StubState:
    return core.StubState(NAME, MODES, {"delaySeconds": 8})


def serve(host: str = "127.0.0.1", port: int = PORT, log_directory: str | None = None):
    st = state()
    return core.make_server(RazorpayHandler, st, host, port, log_directory), st


def _cli_webhook(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(prog="razorpay_stub.py webhook",
                                 description="Send one Razorpay-signed webhook (no stub server needed).")
    ap.add_argument("--url", required=True, help="e.g. http://localhost:8080/api/v1/payments/webhook")
    ap.add_argument("--order", required=True, help="gateway order id (order_…) from the checkout response")
    ap.add_argument("--amount-paise", type=int, required=True, help="the order amount in paise")
    ap.add_argument("--event", default="payment.captured", choices=EVENTS)
    ap.add_argument("--payment", help="payment id (default: a new pay_…)")
    ap.add_argument("--bad-signature", action="store_true", help="sign with the wrong secret (expect 401)")
    ap.add_argument("--replay", action="store_true", help="deliver the identical event twice (same event id)")
    ap.add_argument("--amount-mismatch", action="store_true", help="captured amount 100 paise below the order")
    args = ap.parse_args(argv)
    order = make_order(args.amount_paise, "INR", None, {})
    order["id"] = args.order
    status = "failed" if args.event == "payment.failed" else "captured"
    pay = make_payment(order, status, args.amount_paise - 100 if args.amount_mismatch else None)
    if args.payment:
        pay["id"] = args.payment
    if args.event == "order.paid":
        order.update(status="paid", amount_paid=args.amount_paise, amount_due=0)
    res = send_webhook(args.url, webhook_event(args.event, pay, order), bad_signature=args.bad_signature,
                       replay=args.replay)
    print(json.dumps({"event": args.event, "paymentId": pay["id"], "deliveries": res}))
    return 0 if all(isinstance(r["status"], int) for r in res) else 1


def main(argv=None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if argv[:1] == ["webhook"]:
        return _cli_webhook(argv[1:])
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    core.common_args(ap, PORT)
    args = ap.parse_args(argv)
    srv, st = serve(args.host, args.port, args.log_dir)
    return core.run_forever(srv, st, args.mode)


if __name__ == "__main__":
    sys.exit(main())
