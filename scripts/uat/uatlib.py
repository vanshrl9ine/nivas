"""Shared plumbing for the round-2 UAT scripts in scripts/uat (QA1-J, QA1-K). Standard library only.

The scripts reuse the contract runner (scripts/contract/nivas_contract/runner.py): one LiveCheck per UAT row,
PASS / FAIL / PENDING (row listed in the script's pending file with the ticket it waits on) / FIXED / NOTRUN,
JUnit output, and the same exit codes as smoke-api.py.
"""
from __future__ import annotations

import hashlib
import hmac
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "contract"))

from nivas_contract import runner, testdata  # noqa: E402
from nivas_contract.runner import Asserter, LiveCheck, NotRun, Stop, dig  # noqa: E402,F401

MOCK_WEBHOOK_DEV_SECRET = "dev-only-webhook-secret-change-me"
FIXTURE_DEV_PASSWORD = "demo-password-1234"  # seed-demo.py's fixture sellers, local stacks only
FAKE_PHONE = "+919000000101"  # the fake range every QA run uses (test-strategy §1 principle 6)


def new_run_id() -> str:
    return datetime.now(timezone.utc).strftime("%Y%m%d%H%M") + "-" + secrets.token_hex(2)


def items_of(body) -> list[dict]:
    if isinstance(body, list):
        return [i for i in body if isinstance(i, dict)]
    if isinstance(body, dict):
        for key in ("content", "items", "placements"):
            if isinstance(body.get(key), list):
                return [i for i in body[key] if isinstance(i, dict)]
        if isinstance(body.get("results"), dict):  # GET /search: {results: {content, totalElements}, facets, …}
            return items_of(body["results"])
    return []


@dataclass
class UatCtx(runner.Ctx):
    run_id: str = ""
    fixtures: dict = field(default_factory=dict)
    webhook_secret: str = ""
    ga_client_id: str = ""  # DEC-89, set at the first checkout
    razorpay_stub: str = "http://127.0.0.1:9109"
    made: dict = field(default_factory=dict)   # what this run created, for teardown and the leftover manifest
    script: str = "uat"

    # -- accounts
    def fixture_login(self, role: str) -> str:
        """Bearer token of a seed-demo.py fixture seller ('owner' or 'agent')."""
        key = f"fixture-{role}"
        if key in self._tokens:
            return self._tokens[key]
        email = dig(self.fixtures, "sellers", role)
        if not email:
            raise NotRun("no fixture manifest: run seed-demo.py --placement-fixtures and pass --fixtures")
        password = os.environ.get("NIVAS_UAT_FIXTURE_PASSWORD") or (FIXTURE_DEV_PASSWORD if self.is_local else None)
        if not password:
            raise NotRun("set NIVAS_UAT_FIXTURE_PASSWORD for the fixture sellers on a non-local stack")
        r = self.client.request("POST", "/api/v1/auth/login", body={"email": email, "password": password})
        token = dig(r.json, "accessToken")
        if r.status != 200 or not token:
            raise NotRun(f"cannot sign in as fixture {role} {email}: HTTP {r.status}")
        self._tokens[key] = token
        self._cache[f"user:{key}"] = dig(r.json, "user") or {}
        return token

    def token(self, role: str) -> str:
        if role in ("fixture-owner", "fixture-agent"):
            return self.fixture_login(role.split("-", 1)[1])
        return super().token(role)

    def register_tagged(self, label: str, role: str = "SEEKER") -> str:
        """A fresh e2e+qa1uat-<run>-<label>@nivas.test account; recorded for cleanup-test-data.py."""
        key = f"tagged-{label}"
        if key in self._tokens:
            return key
        email = f"e2e+qa1uat-{self.run_id}-{label}@nivas.test"
        r = self.request("POST", "/auth/register", body={
            "email": email, "password": "Qa1-" + secrets.token_urlsafe(18), "role": role,
            "fullName": f"UAT qa1 {label}", "phone": FAKE_PHONE})
        if r.status != 201 or not dig(r.json, "accessToken"):
            raise Stop(f"could not register {email}: HTTP {r.status} {r.text[:200]}")
        self._tokens[key] = r.json["accessToken"]
        self.made.setdefault("accounts", []).append(email)
        return key

    # -- fixtures
    def fx(self, code: str) -> dict:
        entry = dig(self.fixtures, "fixtures", code)
        if not isinstance(entry, dict) or not entry.get("id"):
            raise NotRun(f"fixture {code} missing: run seed-demo.py --placement-fixtures and pass --fixtures")
        return entry

    # -- money
    def checkout(self, auth: str, package: str, listing_id: str | None = None) -> dict:
        """POST /checkout; returns the order (orderId, gateway block). Raises NotRun when paid plans are off."""
        # DEC-89: the server-side GA4 purchase needs the buyer's GA client id ("digits.digits"); the web sends it
        # with analytics consent. UAT-235 matches it in the GA stub.
        if not self.ga_client_id:
            self.ga_client_id = f"{secrets.randbelow(9 * 10**9) + 10**9}.{int(time.time())}"
        body = {"packageCode": package, "analytics": {"gaClientId": self.ga_client_id}}
        if listing_id:
            body["listingId"] = listing_id
            body["propertyId"] = listing_id  # today's field name; §3.14 names it listingId
        r = self.request("POST", "/checkout", auth=auth, body=body,
                         headers={"Idempotency-Key": f"qa1uat-{self.run_id}-{package}-{listing_id or 'plan'}-"
                                                     f"{len(self.made.get('orders', []))}"})
        if r.status == 409 and dig(r.json, "code") == "paid_plans_disabled":
            raise NotRun("paid plans are off on this stack (NIVAS_PAID_PLANS_ENABLED=false)")
        if r.status != 201:
            raise Stop(f"checkout {package} for {listing_id}: HTTP {r.status} {r.text[:300]}")
        order = dict(r.json)
        order.setdefault("orderId", order.get("id"))
        gateway = order.get("gateway") or {}
        gateway.setdefault("gatewayOrderId", order.get("gatewayOrderId"))
        order["gateway"] = gateway
        self.made.setdefault("orders", []).append(order["orderId"])
        return order

    def order(self, auth: str, order_id: str) -> dict:
        r = self.get(f"/orders/{order_id}", auth=auth)
        return r.json if r.status == 200 and isinstance(r.json, dict) else {}

    def wait_order(self, auth: str, order_id: str, statuses: tuple, seconds: float = 20) -> dict:
        deadline = time.monotonic() + seconds
        while True:
            order = self.order(auth, order_id)
            if order.get("status") in statuses or time.monotonic() >= deadline:
                return order
            time.sleep(0.5)

    def pay(self, a: Asserter, auth: str, package: str, listing_id: str | None = None) -> dict:
        """Checkout, then pay through the configured gateway (signed mock webhook or the Razorpay stub).
        Returns the order once it is PAID; raises NotRun/Stop with the reason otherwise."""
        order = self.checkout(auth, package, listing_id)
        gateway = order["gateway"]
        if gateway.get("name") == "razorpay":
            self._pay_with_stub(gateway["gatewayOrderId"])
        else:
            self._pay_with_mock(gateway["gatewayOrderId"])
        deadline = time.monotonic() + 20
        latest = {}
        while time.monotonic() < deadline:
            latest = self.order(auth, order["orderId"])
            if latest.get("status") == "PAID" and (not listing_id or latest.get("placements") is not None):
                return latest
            time.sleep(0.5)
        raise Stop(f"order {order['orderId']} ({package}) not PAID within 20 s: {json.dumps(latest)[:300]}")

    def _pay_with_mock(self, gateway_order: str) -> None:
        payload = {"id": f"evt_qa1uat{secrets.token_hex(6)}", "event": "payment.captured",
                   "payload": {"payment": {"entity": {"id": f"pay_qa1uat{secrets.token_hex(5)}",
                                                      "order_id": gateway_order, "error_description": None}}}}
        # The client sends json.dumps(body) with default separators, so the signature covers the exact bytes.
        signature = hmac.new(self.webhook_secret.encode(), json.dumps(payload).encode(), hashlib.sha256).hexdigest()
        r = self.request("POST", "/payments/webhook", body=payload, headers={"X-Nivas-Signature": signature})
        if r.status not in (200, 202, 204):
            raise Stop(f"mock webhook refused: HTTP {r.status} {r.text[:200]}")

    def _pay_with_stub(self, gateway_order: str, **options) -> dict:
        webhook = {"url": f"{self.base_url}/api/v1/payments/webhook"}
        webhook.update(options.pop("webhook", {}))
        return stub_call(self.razorpay_stub, "POST", "/__pay",
                         {"orderId": gateway_order, "status": "captured", "webhook": webhook, **options})


def stub_call(base: str, method: str, path: str, body=None, timeout: float = 15):
    """A control call to one of the scripts/stubs servers (or Mailpit); JSON in and out."""
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(f"{base.rstrip('/')}{path}", data=data, method=method,
                                     headers={"Content-Type": "application/json", "Accept": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read()
    except urllib.error.HTTPError as error:
        raise Stop(f"{method} {base}{path}: HTTP {error.code} {error.read()[:200]!r}") from None
    except (urllib.error.URLError, OSError) as error:
        raise NotRun(f"{base} is not reachable ({error}); start it (scripts/stubs/README.md)") from None
    return json.loads(raw) if raw else None


def target_guard(base_url: str, allow_remote: bool, what: str) -> None:
    """UAT scripts buy placements and create listings: never production; a shared stack only on purpose."""
    testdata.refuse_unsafe_target(base_url, allow_remote, what)


def load_fixtures(path: Path | None) -> dict:
    path = path or testdata.run_dir() / "fixtures.json"
    if not path.exists():
        return {}
    return json.loads(path.read_text(encoding="utf-8"))


def finish(ctx: UatCtx, results: list, args, pending_name: str, suite: str) -> int:
    counts = runner.report(results, verbose=args.verbose, pending_name=pending_name)
    if args.junit:
        runner.write_junit(results, args.junit, suite=suite)
    items = ([{"kind": "account", "email": e} for e in ctx.made.get("accounts", [])]
             + [{"kind": "order", "id": o} for o in ctx.made.get("orders", []) if o]
             + [{"kind": "listing", "id": l} for l in ctx.made.get("listings-left", [])])
    if items:
        path = testdata.record_leftovers(ctx.run_id, ctx.base_url, ctx.script, items)
        print(f"recorded {len(items)} leftover items for cleanup-test-data.py in {path}")
    bad = counts.get("FAIL", 0)
    if args.strict:
        bad += counts.get("PENDING", 0) + counts.get("FIXED", 0) + counts.get("NOTRUN", 0)
    return 1 if bad else 0
