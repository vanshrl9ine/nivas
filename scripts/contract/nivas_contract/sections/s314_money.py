"""§3.14 Packages, checkout, orders, delivery, boosts, billing (monetization-service, be2)."""

from __future__ import annotations

import hashlib
import hmac
import json

from .. import gstin as gst
from ..runner import LiveCheck, NotRun
from ..schema import Any, Arr, Bool, Check, Const, Int, MapOf, Nullable, Num, Obj, Str
from .common import DATE, DATETIME, MONEY, NO_STORE, SURFACES_ALL, UUID, ZERO_ID, err, fx
from .data import LISTINGS, ORDER_IDS, PLACEMENT_IDS

SECTION = "3.14"
TITLE = "Packages, checkout, orders, delivery, boosts, billing"
FILE = "3.14-money.json"

INELIGIBLE = ("listing_not_active", "not_your_listing", "sold_out")
PLACEMENT_STATUS = ("LIVE", "ENDED", "RELEASED", "MOVED")


def _no_verified_promise(v):
    for p in v:
        text = f"{p.get('name', '')} {p.get('description', '')}".lower()
        if "verified" in text:
            return f"package {p.get('code')} still promises 'verified' (DEC-05)"
    return None


# §3.14 as amended by DEC-108 (d) to the as-built shape the web reads: pricePaise/priceRupees (no price),
# slotsPerSurface {surface: slots} (no surfaces list), freeSlots {surface: free} or null for a listing pack,
# preview only with ?listingId=.
SURFACE_KEY = "^(" + "|".join(SURFACES_ALL) + ")$"
PREVIEW = Obj(required={"surface": Str(enum=SURFACES_ALL), "scopeKey": Str(r"^([a-z0-9]+(-[a-z0-9]+)*)?$"),
                        "scopeName": Str(), "capacity": Int(min=0), "freeSlots": Int(min=0), "text": Str()})


def _package_rules(v):
    for p in v:
        if p.get("priceRupees") is not None and isinstance(p.get("pricePaise"), int) \
                and round(p["priceRupees"] * 100) != p["pricePaise"]:
            return f"package {p.get('code')}: priceRupees {p['priceRupees']} != pricePaise {p['pricePaise']} / 100"
        if p.get("packageType") == "LISTING" and (p.get("slotsPerSurface") != {} or p.get("freeSlots") is not None):
            return f"listing pack {p.get('code')}: slotsPerSurface must be {{}} and freeSlots null"
        extra = set(p.get("freeSlots") or {}) - set(p.get("slotsPerSurface") or {})
        if extra:
            return f"package {p.get('code')}: freeSlots names surfaces it does not sell: {sorted(extra)}"
    return _no_verified_promise(v)


PACKAGE = Obj(required={
    "id": UUID, "code": Str(r"^[A-Z][A-Z0-9_]*$"), "name": Str(), "description": Str(), "packageType": Str(),
    "pricePaise": Int(min=0), "priceRupees": MONEY, "currency": Const("INR"), "durationDays": Int(min=1),
    "listingQuota": Nullable(Int(min=0)), "autoVerify": Bool(),
    "slotsPerSurface": MapOf(Int(min=0), key_pattern=SURFACE_KEY),
    "freeSlots": Nullable(MapOf(Int(min=0), key_pattern=SURFACE_KEY)),
    "eligible": Bool(), "ineligibleReason": Nullable(Str(enum=INELIGIBLE))},
    optional={"preview": Arr(PREVIEW)}, forbid=("price", "surfaces"))
PACKAGES = Check(Arr(PACKAGE), _package_rules, "DEC-05, DEC-108 d")
CHECKOUT_REQ = Obj(required={"packageCode": Str()},
                   optional={"listingId": UUID, "couponCode": Nullable(Str()),
                             "analytics": Obj(required={"gaClientId": Str()})}, forbid=("scope", "scopeKey", "amount"))


def _paise(v):
    g = v.get("gateway") or {}
    if isinstance(v.get("amount"), (int, float)) and g.get("amountPaise") != round(v["amount"] * 100):
        return f"gateway.amountPaise {g.get('amountPaise')} != amount x 100"
    return None


CHECKOUT = Check(Obj(required={
    "orderId": UUID, "status": Const("PENDING"), "amount": MONEY, "currency": Const("INR"), "expiresAt": DATETIME,
    "gateway": Obj(required={"name": Str(enum=("razorpay", "mock")), "keyId": Str(), "gatewayOrderId": Str(),
                             "amountPaise": Int(min=0), "currency": Const("INR")},
                   forbid=("keySecret", "secret", "webhookSecret"))},
    # DEC-61: the booked scope, always from the listing replica (null for listing packs).
    optional={"scopeKey": Nullable(Str()), "scopeName": Nullable(Str())}), _paise, "amount")
CONFIRM_REQ = Obj(required={"gatewayOrderId": Str(), "gatewayPaymentId": Str(), "signature": Str(r"^[0-9a-f]{64}$")})
ORDER_STATUS = Obj(required={"status": Str()})
ORDER_PLACEMENT = Obj(required={"placementId": UUID, "surface": Str(enum=SURFACES_ALL), "scopeKey": Str(),
                                "scopeName": Str(), "startsOn": DATE, "endsOn": DATE,
                                "status": Str(enum=PLACEMENT_STATUS)})
ORDER = Obj(required={
    "id": UUID, "status": Str(), "expiresAt": Nullable(DATETIME), "failureReason": Nullable(Str()),
    "placements": Arr(ORDER_PLACEMENT), "creditNotes": Arr(Obj()),
    "invoice": Nullable(Obj(required={"number": Str(), "gstin": Nullable(Str()), "placeOfSupply": Str(),
                                      "taxLines": Arr(Obj(required={"name": Str(enum=("CGST", "SGST", "IGST")),
                                                                    "rate": Num(min=0), "amount": MONEY}))}))})
DAY = Obj(required={"day": DATE, "impressions": Int(min=0), "clicks": Int(min=0), "leads": Int(min=0),
                    "eligible": Bool()})
DELIVERY_PLACEMENT = Obj(required={
    "placementId": UUID, "surface": Str(enum=SURFACES_ALL), "surfaceName": Str(), "scopeKey": Str(),
    "startsOn": DATE, "endsOn": DATE, "status": Str(enum=PLACEMENT_STATUS), "impressions": Int(min=0),
    "clicks": Int(min=0), "ctr": Num(min=0, max=1), "leads": Int(min=0), "days": Arr(DAY),
    "ineligibleDays": Arr(DATE)}, optional={"sends": Int(min=0)}, forbid=("seekerId", "phone", "email"))
DELIVERY = Obj(required={"orderId": UUID, "refreshedAt": DATETIME, "placements": Arr(DELIVERY_PLACEMENT)})
CSV = Check(Str(), lambda v: None if v.splitlines()[0] == "date,surface,scope,impressions,clicks,leads"
            else "first line must be date,surface,scope,impressions,clicks,leads", "header")
MY_PLACEMENTS = Arr(DELIVERY_PLACEMENT)
MOVE_REQ = Obj(required={"targetListingId": UUID}, closed=True)
PLACEMENT = Obj(required={"placementId": UUID, "surface": Str(enum=SURFACES_ALL), "scopeKey": Str(),
                          "startsOn": DATE, "endsOn": DATE, "status": Str(enum=PLACEMENT_STATUS)},
                optional={"listingId": UUID, "creditNote": Obj(required={"number": Str(), "amount": MONEY})})
BILLING = Check(Obj(required={"legalName": Str(), "gstin": Nullable(Str()), "addressLine1": Str(),
                              "addressLine2": Nullable(Str()), "city": Str(), "stateCode": Str(r"^\d{2}$"),
                              "pincode": Str(r"^\d{6}$")}),
                lambda v: None if v.get("gstin") is None or (gst.is_valid(v["gstin"]) and
                                                            gst.state_code(v["gstin"]) == v.get("stateCode"))
                else "gstin fails the checksum or stateCode is not derived from it", "GSTIN")

BILLING_JOB = Obj(required={"job": Str(enum=["order-expiry"]), "expired": Int(min=0)})
PLAN_EXPIRY_JOB = Obj(required={"job": Str(enum=["plan-expiry"]), "notified": Int(min=0)})
WEEKLY_DIGEST_JOB = Obj(required={"job": Str(enum=["weekly-digest"]), "weekStart": DATE, "requested": Int(min=0)})

SHAPES = {"BillingJob": BILLING_JOB, "PlanExpiryJob": PLAN_EXPIRY_JOB, "WeeklyDigestJob": WEEKLY_DIGEST_JOB, "Packages": PACKAGES, "CheckoutRequest": CHECKOUT_REQ, "Checkout": CHECKOUT, "ConfirmRequest": CONFIRM_REQ,
          "OrderStatus": ORDER_STATUS, "Order": ORDER, "Delivery": DELIVERY, "DeliveryCsv": CSV,
          "MyPlacements": MY_PLACEMENTS, "MoveRequest": MOVE_REQ, "Placement": PLACEMENT, "BillingDetails": BILLING,
          "Pdf": Str()}

WEBHOOK_DEV_SECRET = "dev-only-razorpay-webhook-secret-change-me"


def _preview(surface, scope, name, cap, free, text):
    return {"surface": surface, "scopeKey": scope, "scopeName": name, "capacity": cap, "freeSlots": free, "text": text}


def _checkout(order_key, amount=499, gateway="razorpay", scope=("bengaluru", "Bengaluru")):
    return {"orderId": ORDER_IDS[order_key], "status": "PENDING", "amount": amount, "currency": "INR",
            "expiresAt": "2026-12-16T15:30:00Z", "scopeKey": scope[0], "scopeName": scope[1],
            "gateway": {"name": gateway, "keyId": "rzp_test_qa1fixture" if gateway == "razorpay" else "mock_key_local",
                        "gatewayOrderId": "order_QA1Fixture0001", "amountPaise": int(amount * 100), "currency": "INR"}}


def webhook_example():
    raw = json.dumps({
        "entity": "event", "account_id": "acc_QA1Fixture", "event": "payment.captured", "contains": ["payment"],
        "payload": {"payment": {"entity": {"id": "pay_QA1Fixture0001", "entity": "payment", "amount": 49900,
                                           "currency": "INR", "status": "captured",
                                           "order_id": "order_QA1Fixture0001", "method": "upi"}}},
        "created_at": 1797433260}, separators=(",", ":"))
    sig = hmac.new(WEBHOOK_DEV_SECRET.encode(), raw.encode(), hashlib.sha256).hexdigest()
    return {"secretEnv": "NIVAS_RAZORPAY_WEBHOOK_SECRET", "devSecret": WEBHOOK_DEV_SECRET, "rawBody": raw,
            "headers": {"Content-Type": "application/json", "X-Razorpay-Signature": sig,
                        "X-Razorpay-Event-Id": "evt_QA1Fixture0001"},
            "note": "signature = hex HMAC-SHA256(secret, raw body); 64 KB cap (413); amount/currency checked"}


def bad_signature_webhook() -> dict:
    """A capture for an order nobody has, signed with the wrong secret on both gateways' headers (DEC-63)."""
    body = json.loads(webhook_example()["rawBody"])
    body.update(account_id="acc_QA1BadSignature", created_at=1797433261)
    body["payload"]["payment"]["entity"].update(id="pay_QA1BadSignature", order_id="order_QA1BadSignature")
    return body


BAD_SIGNATURE_HEADERS = {"X-Razorpay-Signature": "0" * 64, "X-Razorpay-Event-Id": "evt_QA1BadSignature",
                         "X-Nivas-Signature": "0" * 64}


def checkout_signature(order_id: str, payment_id: str, secret: str = "dev-only-razorpay-key-secret-change-me") -> str:
    """Razorpay checkout signature: hex HMAC-SHA256(key secret, order_id + '|' + payment_id)."""
    return hmac.new(secret.encode(), f"{order_id}|{payment_id}".encode(), hashlib.sha256).hexdigest()


EXAMPLES = {"razorpayWebhook": webhook_example(),
            "checkoutConfirm": {"gatewayOrderId": "order_QA1Fixture0001", "gatewayPaymentId": "pay_QA1Fixture0001",
                                "signature": checkout_signature("order_QA1Fixture0001", "pay_QA1Fixture0001"),
                                "keySecretEnv": "NIVAS_RAZORPAY_KEY_SECRET",
                                "devKeySecret": "dev-only-razorpay-key-secret-change-me"}}


def _fixtures():
    F = {}
    def pack(pid, code, name, desc, ptype, paise, days, quota, slots, free, eligible=True, reason=None, preview=None):
        p = {"id": pid, "code": code, "name": name, "description": desc, "packageType": ptype,
             "pricePaise": paise, "priceRupees": paise / 100, "currency": "INR", "durationDays": days,
             "listingQuota": quota, "autoVerify": False, "slotsPerSurface": slots, "freeSlots": free,
             "eligible": eligible, "ineligibleReason": reason}
        if preview is not None:
            p["preview"] = preview
        return p

    FREE = ("bbcc91b8-0000-4000-8000-000000000001", "FREE_LISTING", "Free listing",
            "One live listing, so you can try the platform before paying for it.", "LISTING", 0, 365, 1, {}, None)
    SEARCH = ("bbcc91b8-0000-4000-8000-000000000002", "BOOST_SEARCH", "Top of search",
              "Your listing at the top of matching searches for 30 days.", "BOOST", 49900, 30, None,
              {"SEARCH_TOP": 1})
    LOCALITY = ("bbcc91b8-0000-4000-8000-000000000003", "BOOST_LOCALITY", "Top of locality",
                "Your listing first on its locality page for 30 days.", "BOOST", 29900, 30, None,
                {"LOCALITY_TOP": 1})
    # DEC-108 d: without a scope, freeSlots covers only unscoped surfaces ({} here: both are scoped).
    F["packages"] = fx("Packages", 200, [pack(*FREE), pack(*SEARCH, {}), pack(*LOCALITY, {})],
                       path="/api/v1/packages", notes="gated packages are omitted (PL-10); no preview without listingId")
    F["packages.for-listing"] = fx("Packages", 200, [
        pack(*FREE),
        pack(*SEARCH, {"SEARCH_TOP": 2}, preview=[_preview(
            "SEARCH_TOP", "bengaluru", "Bengaluru", 3, 2,
            "Your 2 BHK in Koramangala will appear at the top of rent searches in Bengaluru that match it")]),
        pack(*LOCALITY, {"LOCALITY_TOP": 0}, eligible=False, reason="sold_out", preview=[_preview(
            "LOCALITY_TOP", "bengaluru-koramangala", "Koramangala, Bengaluru", 2, 0,
            "Both spots in Koramangala are taken until 15 Jan")])],
        path="/api/v1/packages", query={"listingId": LISTINGS["RENT2"][0]}, auth="S",
        notes="freeSlots and preview are in the listing's own scope")
    F["packages.scope"] = fx("Packages", 200, [pack(*LOCALITY, {"LOCALITY_TOP": 0})], path="/api/v1/packages",
                             query={"scope": "bengaluru-koramangala"},
                             notes="T-05: scope is the global locality slug; freeSlots in that scope")
    F["checkout"] = fx("Checkout", 201, _checkout("PENDING"), method="POST", path="/api/v1/checkout", auth="S",
                       req={"packageCode": "BOOST_SEARCH", "listingId": LISTINGS["RENT2"][0],
                            "analytics": {"gaClientId": "1234567890.1797433200"}},
                       req_headers={"Idempotency-Key": "qa1-fixture-checkout-1"})
    F["checkout"]["requestShape"] = "CheckoutRequest"
    F["checkout.mock"] = fx("Checkout", 201, _checkout("PENDING", gateway="mock"), method="POST",
                            path="/api/v1/checkout", auth="S", state="MOCK_GATEWAY")
    # DEC-62: listingId is canonical; propertyId is a deprecated alias; both sent and different is refused.
    F["checkout.listing-mismatch"] = err("invalid_parameter", 400, "listingId and propertyId name different listings",
                                         method="POST", path="/api/v1/checkout", auth="S",
                                         req={"packageCode": "BOOST_SEARCH", "listingId": LISTINGS["RENT2"][0],
                                              "propertyId": LISTINGS["LIVE"][0]})
    # DEC-61: a client-sent city is ignored; the order is for the listing's own scope.
    F["checkout.city-ignored"] = fx("Checkout", 201, _checkout("PENDING"), method="POST", path="/api/v1/checkout",
                                    auth="S", req={"packageCode": "BOOST_SEARCH", "listingId": LISTINGS["RENT2"][0],
                                                   "city": "mumbai"},
                                    notes="DEC-61: city is ignored, never 400; scopeKey is the listing's (bengaluru)")
    F["checkout.listing_not_eligible"] = err("listing_not_eligible", 400, "This listing can't be promoted",
                                             method="POST", path="/api/v1/checkout", auth="S")
    for code, detail in [("package_unavailable", "This package is not on sale"), ("sold_out", "All spots are taken"),
                         ("paid_plans_disabled", "Paid plans are not available yet")]:
        F[f"checkout.{code}"] = err(code, 409, detail, method="POST", path="/api/v1/checkout", auth="S")
    oid = ORDER_IDS["PAID"]
    F["orders.confirm"] = fx("OrderStatus", 200, {"status": "PAID"}, method="POST",
                             path=f"/api/v1/orders/{ORDER_IDS['PENDING']}/confirm", auth="S",
                             req=dict((k, v) for k, v in EXAMPLES["checkoutConfirm"].items()
                                      if k in ("gatewayOrderId", "gatewayPaymentId", "signature")))
    F["orders.confirm"]["requestShape"] = "ConfirmRequest"
    F["orders.confirm.invalid_signature"] = err("invalid_signature", 400, "Payment could not be verified",
                                                method="POST", path=f"/api/v1/orders/{ORDER_IDS['PENDING']}/confirm",
                                                auth="S")
    F["orders.cancel"] = fx("OrderStatus", 200, {"status": "CANCELLED"}, method="POST",
                            path=f"/api/v1/orders/{ORDER_IDS['PENDING']}/cancel", auth="S")
    F["orders.cancel.order_not_pending"] = err("order_not_pending", 409, "This order can't be cancelled",
                                               method="POST", path=f"/api/v1/orders/{oid}/cancel", auth="S")
    F["orders.retry"] = fx("Checkout", 201, _checkout("PENDING"), method="POST",
                           path=f"/api/v1/orders/{ORDER_IDS['FAILED']}/retry", auth="S")
    placement = {"placementId": PLACEMENT_IDS["P3"], "surface": "SEARCH_TOP", "scopeKey": "bengaluru",
                 "scopeName": "Bengaluru", "startsOn": "2026-12-16", "endsOn": "2027-01-15", "status": "LIVE"}
    order = {"id": oid, "status": "PAID", "packageCode": "BOOST_SEARCH", "amount": 499, "currency": "INR",
             "createdAt": "2026-12-16T15:00:00Z", "expiresAt": None, "failureReason": None,
             "placements": [placement], "creditNotes": [],
             "invoice": {"number": "NIV/2026-27/000123", "gstin": "29ABCDE1234F1ZW", "placeOfSupply": "29-Karnataka",
                         "taxLines": [{"name": "CGST", "rate": 9, "amount": 38.06},
                                      {"name": "SGST", "rate": 9, "amount": 38.06}]}}
    F["orders.get.paid"] = fx("Order", 200, order, path=f"/api/v1/orders/{oid}", auth="S", headers=NO_STORE)
    for k, reason in [("PENDING", None), ("FAILED", "payment_failed"), ("EXPIRED", "order_expired"),
                      ("CANCELLED", None)]:
        F[f"orders.get.{k.lower()}"] = fx("Order", 200, dict(order, id=ORDER_IDS[k], status=k, placements=[],
                                                             invoice=None, failureReason=reason,
                                                             expiresAt="2026-12-16T15:30:00Z"),
                                          path=f"/api/v1/orders/{ORDER_IDS[k]}", auth="S", headers=NO_STORE,
                                          state=f"ORDER_{k}")
    F["orders.get.refunded"] = fx("Order", 200, dict(order, id=ORDER_IDS["REFUNDED"], status="REFUNDED",
                                                     placements=[dict(placement, status="RELEASED")],
                                                     creditNotes=[{"number": "NIV/CN/2026-27/000007", "amount": 499,
                                                                   "reason": "not_delivered"}]),
                                  path=f"/api/v1/orders/{ORDER_IDS['REFUNDED']}", auth="S", headers=NO_STORE,
                                  state="ORDER_REFUNDED")
    F["orders.get.not-mine"] = err("not_found", 404, "No such order", path=f"/api/v1/orders/{ZERO_ID}", auth="U",
                                   notes="any signed-in account gets 404 for an order it did not place")
    F["orders.delivery.not-mine"] = err("not_found", 404, "No such order", path=f"/api/v1/orders/{ZERO_ID}/delivery",
                                        auth="U")
    days = [{"day": "2026-12-16", "impressions": 98, "clicks": 4, "leads": 1, "eligible": True},
            {"day": "2026-12-17", "impressions": 0, "clicks": 0, "leads": 0, "eligible": False}]
    F["orders.delivery"] = fx("Delivery", 200, {"orderId": oid, "refreshedAt": "2026-12-17T10:00:00Z", "placements": [
        dict(placement, surfaceName="Top of search", impressions=98, clicks=4, ctr=0.0408, leads=1, days=days,
             ineligibleDays=["2026-12-17"])]}, path=f"/api/v1/orders/{oid}/delivery", auth="S", headers=NO_STORE)
    F["orders.delivery.alert"] = fx("Delivery", 200, {"orderId": oid, "refreshedAt": "2026-12-17T10:00:00Z",
                                                      "placements": [dict(placement, placementId=PLACEMENT_IDS["A1"],
                                                                          surface="ALERT_EMAIL", scopeKey="",
                                                                          scopeName="All of India",
                                                                          surfaceName="Sponsored home in alerts",
                                                                          impressions=40, clicks=2, ctr=0.05, leads=0,
                                                                          sends=55, days=days, ineligibleDays=[])]},
                                    path=f"/api/v1/orders/{ORDER_IDS['REFUNDED']}/delivery", auth="S", headers=NO_STORE)
    F["orders.delivery.csv"] = fx("DeliveryCsv", 200,
                                  "date,surface,scope,impressions,clicks,leads\n2026-12-16,SEARCH_TOP,bengaluru,98,4,1\n",
                                  path=f"/api/v1/orders/{oid}/delivery.csv", auth="S",
                                  headers={"Content-Type": "text/csv"})
    F["orders.invoice.pdf"] = fx("Pdf", 200, "%PDF-1.4\n% qa1 fixture placeholder\n", path=f"/api/v1/orders/{oid}/invoice.pdf",
                                 auth="S", headers={"Content-Type": "application/pdf",
                                                    "Content-Disposition": 'attachment; filename="NIV-2026-27-000123.pdf"'})
    F["payments.webhook"] = fx("NoBody", 200, None, method="POST", path="/api/v1/payments/webhook",
                               req=json.loads(EXAMPLES["razorpayWebhook"]["rawBody"]),
                               req_headers={k: v for k, v in EXAMPLES["razorpayWebhook"]["headers"].items()
                                            if k != "Content-Type"},
                               notes="send rawBody byte for byte; the response body is not specified")
    # DEC-63 and BE2-08: a bad signature is 401 (the provider retries), the body is capped at 64 KiB, and more than
    # 30 bad signatures a minute from one address is 429. Razorpay reads X-Razorpay-Signature, the mock gateway
    # X-Nivas-Signature only.
    F["payments.webhook.invalid_signature"] = err(
        "invalid_signature", 401, "The webhook signature is not valid", method="POST", path="/api/v1/payments/webhook",
        req=bad_signature_webhook(), notes="stored as {bodySha256, bodyBytes, signatureSha256} only; nothing paid")
    F["payments.webhook.payload_too_large"] = err(
        "payload_too_large", 413, "The webhook body is larger than 64 KiB", method="POST",
        path="/api/v1/payments/webhook", scenario="webhook-too-large", notes="also for a chunked body")
    F["payments.webhook.rate_limited"] = err(
        "rate_limited", 429, "Too many requests", method="POST", path="/api/v1/payments/webhook",
        headers={"Retry-After": "60"}, scenario="webhook-bad-signature-flood",
        notes="more than 30 bad signatures a minute from one address")
    F["checkout.idempotency_key_reused"] = err(
        "idempotency_key_reused", 409, "This Idempotency-Key was already used for a different checkout",
        method="POST", path="/api/v1/checkout", auth="S", scenario="idempotency-key-reused",
        notes="the same key with the same purchase answers the first order again; a malformed key is 400")
    F["admin.billing.job"] = fx("BillingJob", 202, {"job": "order-expiry", "expired": 0}, method="POST",
                                path="/api/v1/admin/billing/jobs/order-expiry/run", auth="A",
                                notes="404 when NIVAS_ENV=production")
    # T-27 triggers (BE2-22, BE2-28): ADMIN, 202; outside production only
    F["admin.billing.plan-expiry"] = fx("PlanExpiryJob", 202, {"job": "plan-expiry", "notified": 0}, method="POST",
                                        path="/api/v1/admin/billing/jobs/plan-expiry/run", auth="A",
                                        notes="billing.plan_expiring 7 days ahead, once per plan and date (DEC-87)")
    F["admin.analytics.weekly-digest"] = fx(
        "WeeklyDigestJob", 202, {"job": "weekly-digest", "weekStart": "2026-12-07", "requested": 0}, method="POST",
        path="/api/v1/analytics/admin/jobs/weekly-digest/run", query={"weekStart": "2026-12-07"}, auth="A",
        notes="weekStart is a Monday (default: last week, IST); a week already sent answers requested 0 (DEC-91)")
    # boosts
    F["placements.mine"] = fx("MyPlacements", 200, [dict(placement, surfaceName="Top of search", impressions=98,
                                                         clicks=4, ctr=0.0408, leads=1, days=days,
                                                         ineligibleDays=[])],
                              path="/api/v1/placements/mine", query={"listingId": LISTINGS["P3"][0]}, auth="S",
                              headers=NO_STORE)
    F["placements.move"] = fx("Placement", 200, dict(placement, listingId=LISTINGS["P2"][0]), method="POST",
                              path=f"/api/v1/placements/{PLACEMENT_IDS['P3']}/move", auth="owner",
                              req={"targetListingId": LISTINGS["P2"][0]})
    F["placements.move"]["requestShape"] = "MoveRequest"
    F["placements.move.listing_not_eligible"] = err("listing_not_eligible", 400, "That listing is not live",
                                                    method="POST", path=f"/api/v1/placements/{PLACEMENT_IDS['P3']}/move",
                                                    auth="owner")
    for code in ("scope_mismatch", "already_promoted"):
        F[f"placements.move.{code}"] = err(code, 409, code.replace("_", " "), method="POST",
                                           path=f"/api/v1/placements/{PLACEMENT_IDS['P3']}/move", auth="owner")
    F["placements.move.not-owned"] = err("not_found", 404, "No such placement", method="POST",
                                         path=f"/api/v1/placements/{PLACEMENT_IDS['P4']}/move", auth="owner")
    F["placements.end"] = fx("Placement", 200, dict(placement, status="ENDED", endsOn="2026-12-20",
                                                    creditNote={"number": "NIV/CN/2026-27/000008", "amount": 416.0}),
                             method="POST", path=f"/api/v1/placements/{PLACEMENT_IDS['P3']}/end", auth="owner")
    F["admin.placements.cancel"] = fx("NoBody", 204, None, method="POST",
                                      path=f"/api/v1/admin/placements/{PLACEMENT_IDS['P3']}/cancel", auth="A",
                                      req={"reason": "Listing taken down after a fraud report"},
                                      notes="reason (at most 500 characters) is audited with the admin; required "
                                            "after B2-W2-6 (DEC-92 f)")
    F["admin.placements.cancel.reason-too-long"] = err(
        "validation_failed", 400, "reason is at most 500 characters", method="POST",
        path=f"/api/v1/admin/placements/{PLACEMENT_IDS['P3']}/cancel", auth="A", scenario="cancel-reason-too-long")
    F["admin.placements.cancel.forbidden"] = err("forbidden", 403, "You do not have access to this resource",
                                                 method="POST",
                                                 path=f"/api/v1/admin/placements/{PLACEMENT_IDS['P3']}/cancel", auth="U")
    billing = {"legalName": "Southside Homes LLP", "gstin": "29ABCDE1234F1ZW", "addressLine1": "12, 80 Feet Road",
               "addressLine2": None, "city": "Bengaluru", "stateCode": "29", "pincode": "560034"}
    F["billing.get"] = fx("BillingDetails", 200, billing, path="/api/v1/me/billing-details", auth="U", headers=NO_STORE)
    F["billing.get.empty"] = fx("NoBody", 204, None, path="/api/v1/me/billing-details", auth="U")
    F["billing.put.maharashtra"] = fx("BillingDetails", 200, dict(billing, gstin="27ABCDE1234F1Z0", stateCode="27",
                                                                  city="Mumbai", pincode="400050"),
                                      method="PUT", path="/api/v1/me/billing-details", auth="U",
                                      notes="buyer outside NIVAS_GST_STATE_CODE -> IGST on invoices")
    F["billing.put.invalid_gstin"] = err("invalid_gstin", 400, "Check the GSTIN", method="PUT",
                                         path="/api/v1/me/billing-details", auth="U",
                                         req=dict(billing, gstin="29ABCDE1234F1Z5"))
    return F


FIXTURES = _fixtures()


def c_packages(ctx, a):
    r = ctx.get("/packages")
    a.status(r, 200)
    a.shape(r, PACKAGES)
    a.no_exponent(r)
    for p in r.json or []:
        a.that("preview" not in p, f"{p.get('code')}: preview without ?listingId=")


def c_packages_scope(ctx, a):
    """DEC-108 d: with ?scope=, freeSlots covers every surface of each placement package in that scope."""
    r = ctx.get("/packages", {"scope": "bengaluru-koramangala"})
    a.status(r, 200)
    a.shape(r, PACKAGES)
    for p in r.json or []:
        if p.get("packageType") == "LISTING":
            continue
        missing = set(p.get("slotsPerSurface") or {}) - set(p.get("freeSlots") or {})
        a.that(not missing, f"{p.get('code')}: freeSlots lacks {sorted(missing)} with ?scope=")
        a.that("preview" not in p, f"{p.get('code')}: preview without ?listingId=")


def c_checkout_anon(ctx, a):
    a.status(ctx.request("POST", "/checkout", body={"packageCode": "BOOST_SEARCH"}), 401)


def _own_active_listing(ctx) -> dict:
    mine = ctx.get("/properties/mine", {"status": "ACTIVE", "size": 50}, auth="owner")
    items = [i for i in ((mine.json or {}).get("content") or []) if i.get("status") == "ACTIVE"]
    if len(items) < 2:
        raise NotRun("the owner account needs two ACTIVE listings")
    return items


def c_checkout_listing_mismatch(ctx, a):
    """DEC-62: listingId and propertyId both sent and different -> 400 invalid_parameter (nothing ordered)."""
    first, second = _own_active_listing(ctx)[:2]
    r = ctx.request("POST", "/checkout", auth="owner", body={"packageCode": "BOOST_CITY_HOME",
                                                             "listingId": first["id"], "propertyId": second["id"]},
                    headers={"Idempotency-Key": f"qa1-contract-mismatch-{ctx.run_id}-{first['id'][:8]}"})
    a.problem(r, 400, "invalid_parameter")


def c_checkout_city_ignored(ctx, a):
    """DEC-61: a city that is not the listing's is ignored; the order's scope is the listing's."""
    full = []
    for listing in _own_active_listing(ctx):
        other = "mumbai" if listing.get("citySlug") != "mumbai" else "pune"
        r = ctx.request("POST", "/checkout", auth="owner", body={"packageCode": "BOOST_CITY_HOME",
                                                                 "listingId": listing["id"], "city": other},
                        headers={"Idempotency-Key": f"qa1-contract-city-{ctx.run_id}-{listing['id'][:8]}"})
        if r.status == 409 and (r.json or {}).get("code") in ("sold_out", "slot_unavailable", "slots_unavailable"):
            full.append(listing.get("citySlug"))
            continue
        break
    else:
        raise NotRun(f"CITY_HOME_FEATURED is sold out in every city of the owner's live listings ({full})")
    a.status(r, 201)
    a.shape(r, CHECKOUT)
    body = r.json or {}
    a.that(body.get("scopeKey") == listing.get("citySlug"),
           f"booked scope {body.get('scopeKey')!r}, listing is in {listing.get('citySlug')!r}")
    if body.get("orderId"):
        ctx.request("POST", f"/orders/{body['orderId']}/cancel", auth="owner")  # give the slot back


def c_order_not_mine(ctx, a):
    a.status(ctx.get("/orders/00000000-0000-4000-8000-000000000000", auth="seeker"), 404)


def c_delivery_not_mine(ctx, a):
    a.status(ctx.get("/orders/00000000-0000-4000-8000-000000000000/delivery", auth="seeker"), 404)


def c_placements_mine_anon(ctx, a):
    a.status(ctx.get("/placements/mine"), 401)


def c_admin_cancel_seeker(ctx, a):
    a.problem(ctx.request("POST", "/admin/placements/00000000-0000-4000-8000-000000000000/cancel", auth="seeker",
                          body={"reason": "qa1 contract: access check"}),
              403, "forbidden")


def c_webhook_bad_signature(ctx, a):
    """DEC-63: a wrongly signed webhook is 401 invalid_signature (it was 200), whichever gateway is configured."""
    r = ctx.request("POST", "/payments/webhook", body=bad_signature_webhook(), headers=BAD_SIGNATURE_HEADERS)
    a.problem(r, 401, "invalid_signature")


def c_admin_jobs_seeker(ctx, a):
    a.problem(ctx.request("POST", "/admin/billing/jobs/order-expiry/run", auth="seeker"), 403, "forbidden")


def c_billing_get(ctx, a):
    r = ctx.get("/me/billing-details", auth="seeker")
    a.status(r, 200, 204)
    if r.status == 200:
        a.shape(r, BILLING)
    a.cache(r, "private, no-store")


def c_billing_invalid(ctx, a):
    r = ctx.request("PUT", "/me/billing-details", auth="seeker",
                    body={"legalName": "qa1 contract check", "gstin": "29ABCDE1234F1Z5", "addressLine1": "1 Test Road",
                          "addressLine2": None, "city": "Bengaluru", "pincode": "560034"})
    a.problem(r, 400, "invalid_gstin")


CHECKS = [
    LiveCheck("3.14.packages", "GET /packages: shape, surfaces, preview, no 'verified' promise", c_packages),
    LiveCheck("3.14.packages-scope", "GET /packages?scope=bengaluru-koramangala previews that scope", c_packages_scope),
    LiveCheck("3.14.checkout-anonymous", "checkout anonymous -> 401", c_checkout_anon),
    LiveCheck("3.14.checkout-listing-mismatch", "listingId and propertyId differ -> 400 (DEC-62)",
              c_checkout_listing_mismatch, writes=True),
    LiveCheck("3.14.checkout-city-ignored", "a sent city is ignored; scope is the listing's (DEC-61)",
              c_checkout_city_ignored, writes=True),
    LiveCheck("3.14.order-not-mine", "someone else's order -> 404", c_order_not_mine),
    LiveCheck("3.14.delivery-not-mine", "someone else's delivery report -> 404", c_delivery_not_mine),
    LiveCheck("3.14.placements-mine-anonymous", "GET /placements/mine anonymous -> 401", c_placements_mine_anon),
    LiveCheck("3.14.admin-placement-cancel-seeker", "admin placement cancel as seeker -> 403", c_admin_cancel_seeker),
    LiveCheck("3.14.webhook-bad-signature", "a wrongly signed payment webhook -> 401 invalid_signature (DEC-63)",
              c_webhook_bad_signature, writes=True),
    LiveCheck("3.14.admin-billing-jobs-seeker", "admin billing job as seeker -> 403", c_admin_jobs_seeker, writes=True),
    LiveCheck("3.14.billing-details-get", "GET /me/billing-details -> 200 or 204, private", c_billing_get),
    LiveCheck("3.14.billing-details-invalid-gstin", "PUT an invalid GSTIN -> 400 invalid_gstin", c_billing_invalid,
              writes=True),
]
for _c in CHECKS:
    _c.section = SECTION
