#!/usr/bin/env python3
"""
Exercises the monetisation flow end to end against a running instance.

    python3 scripts/demo-billing.py

Walks the whole path a paying seller takes:

  1. the free plan's one-listing quota actually blocks a second listing
  2. buying a listing pack lifts it
  3. buying an Audience Maximizer takes over a city home page
  4. the same slot cannot then be sold to anybody else
  5. a replayed webhook does not fulfil twice
  6. a webhook with a bad signature is refused

The seller is a fresh, tagged test account (e2e+demobilling-<run>-seller@nivas.test); it and its orders are
written to the leftover manifest for scripts/cleanup-test-data.py, and its listings are archived at the end
unless --keep is given. A non-local --base-url needs --allow-remote; NIVAS_PROD_HOST is always refused.

No real money and no provider account: the mock gateway signs webhooks with real
HMAC-SHA256, so the verification path exercised here is the one production uses.

Standard library only.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import hmac
import json
import random
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent / "contract"))
from nivas_contract import testdata  # noqa: E402

DEFAULT_BASE = "http://localhost:8080"
# Must match nivas.payments.webhook-secret.
DEFAULT_SECRET = "dev-only-webhook-secret-change-me"

PASS = "  \033[32mPASS\033[0m"
FAIL = "  \033[31mFAIL\033[0m"


class Api:
    def __init__(self, base_url: str):
        self.base_url = base_url
        self.token: str | None = None

    def call(self, method: str, path: str, body: Any = None,
             headers: dict[str, str] | None = None, raw_body: str | None = None):
        url = f"{self.base_url}{path}"
        data = (raw_body.encode() if raw_body is not None
                else json.dumps(body).encode() if body is not None else None)

        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/json")
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if self.token:
            request.add_header("Authorization", f"Bearer {self.token}")
        for key, value in (headers or {}).items():
            request.add_header(key, value)

        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                text = response.read().decode()
                return response.status, (json.loads(text) if text else None)
        except urllib.error.HTTPError as error:
            text = error.read().decode(errors="replace")
            try:
                return error.code, json.loads(text)
            except json.JSONDecodeError:
                return error.code, {"raw": text}
        except urllib.error.URLError as error:
            raise SystemExit(
                f"Could not reach {self.base_url} ({error.reason}). Is the API running?")

    def get(self, path, **kw):
        return self.call("GET", path, **kw)

    def post(self, path, body=None, **kw):
        return self.call("POST", path, body, **kw)

    def patch(self, path, body=None, **kw):
        return self.call("PATCH", path, body, **kw)

    def delete(self, path, **kw):
        return self.call("DELETE", path, **kw)


results: list[tuple[bool, str]] = []


def check(condition: bool, description: str, detail: str = "") -> bool:
    results.append((condition, description))
    print(f"{PASS if condition else FAIL}  {description}")
    if detail and not condition:
        print(f"        {detail}")
    return condition


def sign(body: str, secret: str) -> str:
    return hmac.new(secret.encode(), body.encode(), hashlib.sha256).hexdigest()


def webhook_body(gateway_order_id: str, captured: bool = True, event_id: str | None = None) -> str:
    """A payload shaped like the provider's, which the mock gateway parses."""
    return json.dumps({
        "id": event_id or f"evt_{uuid.uuid4().hex[:16]}",
        "event": "payment.captured" if captured else "payment.failed",
        "payload": {"payment": {"entity": {
            "id": f"pay_{uuid.uuid4().hex[:14]}",
            "order_id": gateway_order_id,
            "error_description": None if captured else "Card declined",
        }}},
    })


def login(api: Api, email: str, password: str) -> dict:
    status, body = api.post("/api/v1/auth/login", {"email": email, "password": password})
    if status != 200:
        raise SystemExit(f"Could not sign in as {email}: {body}")
    api.token = body["accessToken"]
    return body["user"]


def gateway_order_id(order: dict) -> str | None:
    """Checkout returns gatewayOrderId at the top level today and inside a gateway block after BE2-19."""
    return order.get("gatewayOrderId") or (order.get("gateway") or {}).get("gatewayOrderId")


def checkout(api: Api, request: dict) -> tuple[int, Any]:
    status, order = api.post("/api/v1/checkout", request)
    if status == 409 and "paid_plans_disabled" in json.dumps(order):
        raise SystemExit(
            "Checkout refused with 409 paid_plans_disabled: monetization runs with NIVAS_PAID_PLANS_ENABLED=false "
            "(DEC-04). This demo buys plans through the mock gateway, so run it against a stack started with "
            "NIVAS_PAID_PLANS_ENABLED=true (local, CI or the demo stack).")
    if status == 201 and isinstance(order, dict) and order.get("orderId"):
        created["orders"].append(order["orderId"])
    return status, order


# What this run created, for the leftover manifest and the archive step at the end.
created: dict[str, list] = {"accounts": [], "listings": [], "orders": []}


def register_fresh_seller(api: Api, run_id: str) -> dict:
    """
    A brand-new owner for the quota walkthrough.

    Deliberately not the demo account. The seeder has already put that one on a
    paid pack, so the free plan's limit could not be shown with it. Testing an
    entitlement rule against pre-existing state proves nothing about the rule.
    """
    email = f"e2e+demobilling-{run_id}-seller@nivas.test"
    password = "demo-password-1234"
    status, body = api.post("/api/v1/auth/register", {
        "email": email, "password": password,
        "fullName": "Quota Demo Seller", "role": "OWNER",
    })
    if status != 201:
        raise SystemExit(f"Could not register a demo seller: {body}")
    created["accounts"].append(email)
    api.token = body["accessToken"]
    return body["user"]


# One seeded locality per city the demo lists in.
CITY_CENTRES = {
    "Bengaluru": (12.9352, 77.6245), "Mumbai": (19.1364, 72.8296), "Pune": (18.5912, 73.7389),
    "Hyderabad": (17.4401, 78.3489), "Chennai": (12.9010, 80.2279), "Gurugram": (28.4930, 77.0920),
    "Noida": (28.6270, 77.3720), "Delhi": (28.5245, 77.2066),
}
# A real pincode in each city: a Bengaluru pincode on a Pune listing is wrong data on a public page.
CITY_PINCODES = {
    "Bengaluru": "560034", "Mumbai": "400050", "Pune": "411045", "Hyderabad": "500081",
    "Chennai": "600096", "Gurugram": "122002", "Noida": "201301", "Delhi": "110017",
}
CITY_STATES = {
    "Bengaluru": "Karnataka", "Mumbai": "Maharashtra", "Pune": "Maharashtra", "Hyderabad": "Telangana",
    "Chennai": "Tamil Nadu", "Gurugram": "Haryana", "Noida": "Uttar Pradesh", "Delhi": "Delhi",
}


def listing_title(adjective: str, bedrooms: int, city: str) -> str:
    """Built from the listing's own fields, so the title never claims a bedroom count or city it does not have."""
    return f"{adjective} {bedrooms} BHK apartment for rent in {city}"


def create_listing(api: Api, adjective: str, city: str = "Bengaluru", bedrooms: int = 2,
                   price: int | None = None) -> str:
    """
    A complete, publishable listing.

    The price is varied rather than fixed. Every listing at an identical price
    makes the market-comparison percentiles degenerate — p25, median and p75 all
    land on the same number — which looks like a broken aggregation when it is
    simply what that data means.
    """
    centre = CITY_CENTRES.get(city, CITY_CENTRES["Bengaluru"])
    status, body = api.post("/api/v1/properties", {
        "title": listing_title(adjective, bedrooms, city),
        "description": "A well-kept home close to shops, transport and parks.",
        "listingType": "RENT", "propertyType": "APARTMENT",
        "price": price if price is not None else random.randrange(22000, 95000, 500),
        "priceNegotiable": True,
        "bedrooms": bedrooms, "bathrooms": max(1, bedrooms), "balconies": 1,
        "furnishing": "SEMI_FURNISHED",
        "carpetAreaSqft": 420 + bedrooms * 300, "builtUpAreaSqft": int((420 + bedrooms * 300) * 1.2),
        "city": city, "state": CITY_STATES.get(city, "Karnataka"),
        "pincode": CITY_PINCODES.get(city, CITY_PINCODES["Bengaluru"]),
        # Coordinates must be in the listing's city, or publishing is refused.
        "latitude": centre[0], "longitude": centre[1],
        "amenities": ["PARKING", "LIFT"],
        "images": [{"url": f"https://cdn.nivas.test/{i}.jpg"} for i in range(1, 4)],
    })
    if status != 201:
        raise SystemExit(f"Could not create a listing: {body}")
    created["listings"].append(body["id"])
    return body["id"]


def publish(api: Api, property_id: str, patience_seconds: float = 0):
    """
    Submits and publishes a listing.

    With patience, a 409 is retried until the deadline. A plan bought a moment
    ago reaches the listing service as an event (outbox, then Kafka), so for a
    second or so after the webhook the quota there is still the old one.
    """
    api.patch(f"/api/v1/properties/{property_id}/status", {"status": "PENDING_REVIEW"})
    deadline = time.monotonic() + patience_seconds
    while True:
        status, body = api.patch(f"/api/v1/properties/{property_id}/status",
                                 {"status": "ACTIVE"})
        if status != 409 or time.monotonic() >= deadline:
            return status, body
        time.sleep(0.5)


def eventually(probe, timeout_seconds: float = 15):
    """
    Polls probe() until it returns something truthy, or the deadline passes.

    Services learn about each other's changes through events, so a read made
    straight after a write elsewhere can legitimately still see the old state.
    """
    deadline = time.monotonic() + timeout_seconds
    while True:
        value = probe()
        if value or time.monotonic() >= deadline:
            return value
        time.sleep(0.5)


def wait_until_indexed(api: Api, property_id: str, timeout_seconds: int = 30) -> bool:
    """
    Blocks until a listing reaches the search index.

    Publishing is deliberately asynchronous — Postgres, then outbox, then Kafka,
    then Elasticsearch — so anything that reads the index has to wait. The home
    page hydrates promoted listings from the index, which means a takeover
    bought a millisecond ago legitimately has nothing to show yet.
    """
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        _, found = api.get("/api/v1/search?" + urllib.parse.urlencode({"size": 50}))
        if any(item["id"] == property_id for item in found["results"]["content"]):
            return True
        time.sleep(1)
    return False


def pay(api: Api, secret: str, package_code: str, property_id: str | None = None,
        city: str | None = None) -> tuple[int, Any]:
    """Checkout, then deliver a signed 'captured' webhook, as the provider would."""
    request: dict[str, Any] = {"packageCode": package_code}
    if property_id:
        # propertyId today; the round-2 contract (backlog §3.14) names it listingId. Both until BE2-19 settles it.
        request["propertyId"] = property_id
        request["listingId"] = property_id
    if city:
        request["city"] = city

    status, order = checkout(api, request)
    if status != 201:
        return status, order

    body = webhook_body(gateway_order_id(order))
    api.post("/api/v1/payments/webhook", raw_body=body,
             headers={"X-Nivas-Signature": sign(body, secret)})
    return status, order


# Cities the takeover walkthrough may use. It needs one whose home page nobody
# has already bought, because a previous run's placement is still live and the
# platform is quite correctly refusing to sell the same slots twice.
TAKEOVER_CITIES = ["Mumbai", "Pune", "Hyderabad", "Chennai", "Gurugram", "Noida", "Delhi"]


def pick_free_city(api: "Api") -> str | None:
    """
    The first city whose Audience Maximizer inventory is still available.

    Without this the demo is only correct the first time it is run: the slots
    bought by the previous run are still live, so the purchase is refused and
    three checks fail for a reason that is the system working as designed.
    """
    for city in TAKEOVER_CITIES:
        status, packages = api.get(
            "/api/v1/packages?" + urllib.parse.urlencode({"city": city}))
        if status != 200:
            continue
        maximizer = next((p for p in packages if p["code"] == "AUDIENCE_MAXIMIZER"), None)
        if not maximizer:
            continue
        free = maximizer.get("freeSlots") or {}
        wanted = maximizer.get("slotsPerSurface") or {}
        if all(free.get(surface, 0) >= count for surface, count in wanted.items()):
            return city
    return None


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default=DEFAULT_BASE)
    parser.add_argument("--secret", default=DEFAULT_SECRET)
    parser.add_argument("--allow-remote", action="store_true",
                        help="allow a non-local --base-url (staging, the shared demo stack); never production")
    parser.add_argument("--keep", action="store_true", help="leave the run's listings live at the end")
    args = parser.parse_args()
    # Before any request: never production, and a shared stack only on purpose.
    testdata.refuse_unsafe_target(args.base_url, args.allow_remote, "demo-billing.py")

    run_id = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%d%H%M") + "-" + uuid.uuid4().hex[:4]
    api = Api(args.base_url)
    try:
        return walkthrough(api, args, run_id)
    finally:
        finish(api, args, run_id)


def finish(api: Api, args, run_id: str) -> None:
    """Archives what the run listed (unless --keep) and records the run's residue for the cleanup script."""
    if api.token and not args.keep:
        archived = sum(1 for listing in created["listings"]
                       if api.delete(f"/api/v1/properties/{listing}")[0] in (200, 204))
        if created["listings"]:
            print(f"\nArchived {archived}/{len(created['listings'])} listings this run created (--keep to leave them)")
    items = ([{"kind": "account", "email": email} for email in created["accounts"]]
             + [{"kind": "order", "id": order} for order in created["orders"]]
             + ([{"kind": "listing", "id": listing} for listing in created["listings"]] if args.keep else []))
    if items:
        path = testdata.record_leftovers(run_id, args.base_url, "demo-billing.py", items)
        print(f"Recorded {len(items)} leftover items for scripts/cleanup-test-data.py in {path}")


def paid_plans_auto_verify(api: Api) -> bool:
    """True while some package still grants the verified badge (before BE2-07's launch catalogue)."""
    status, packages = api.get("/api/v1/packages")
    if status != 200 or not isinstance(packages, list):
        return False
    return any(p.get("autoVerify") is True or "verified" in str(p.get("description") or "").lower()
               for p in packages)


def walkthrough(api: Api, args, run_id: str) -> int:
    print(f"\nRun {run_id} against {args.base_url}\n")

    # ---------------------------------------------------------------- quota
    print("The free plan's one-listing quota")
    seller = register_fresh_seller(api, run_id)
    print(f"  as {seller.get('email')}")

    _, ent = api.get("/api/v1/me/entitlements")
    check(ent["packageCode"] == "FREE_LISTING", "a new seller starts on the free plan")
    check(ent["listingsAllowed"] == 1, "which allows exactly one live listing")
    check(ent["listingsUsed"] == 0, "with none used yet")

    first = create_listing(api, "Bright", "Bengaluru", 2)
    status, _ = publish(api, first)
    check(status == 200, "the first listing publishes")

    second = create_listing(api, "Quiet", "Bengaluru", 2)
    status, body = publish(api, second)
    check(status == 409, "the second is refused with 409", f"got {status}: {body}")
    # DEC-112 (c): a neutral refusal with the plan's numbers; the wording never
    # pushes an upgrade, since listing cannot tell whether paid plans are on.
    body = body if isinstance(body, dict) else {}
    check(body.get("code") == "plan_limit_reached",
          "with code plan_limit_reached", f"got {body.get('code')!r}")
    check(body.get("listingsAllowed") == 1 and body.get("listingsUsed") == 1,
          "and says the plan allows one listing and one is in use",
          f"got allowed={body.get('listingsAllowed')!r} used={body.get('listingsUsed')!r}")
    check("upgrade" not in json.dumps(body).lower(),
          "without telling the seller to upgrade")

    # ------------------------------------------------------------- upgrade
    print("\nBuying a listing pack")
    status, _ = pay(api, args.secret, "LISTING_5")
    check(status == 201, "checkout created an order")

    _, ent = api.get("/api/v1/me/entitlements")
    check(ent["packageCode"] == "LISTING_5", "the webhook granted the new plan")
    check(ent["listingsAllowed"] == 5, "quota lifted to five")

    status, body = publish(api, second, patience_seconds=30)
    check(status == 200, "the second listing publishes now", f"got {status}: {body}")

    if paid_plans_auto_verify(api):
        # Old catalogue: a paid plan still grants the badge (removed by BE2-07, F-42 held under DEC-14).
        detail = eventually(lambda: (lambda d: d if d.get("verified") else None)(
            api.get(f"/api/v1/properties/{second}")[1])) or {}
        check(detail.get("verified") is True, "and a paid plan carries the verified badge (pre-launch catalogue)")
    else:
        _, detail = api.get(f"/api/v1/properties/{second}")
        check((detail or {}).get("verified") is not True, "and paying does not buy a verified badge (BE2-07)",
              f"verified was {(detail or {}).get('verified')}")
        _, ent = api.get("/api/v1/me/entitlements")
        check(not (ent or {}).get("autoVerify"), "nor does the plan's entitlement promise one",
              f"entitlements were {ent}")

    # ------------------------------------------------------------ takeover
    print("\nAudience Maximizer: taking over a city")
    city = pick_free_city(api)
    if city is None:
        print("  SKIP  every city's hero slots are already sold for today.")
        print("        Placements last 30 days; clear them to run this part again:")
        print("        docker exec nivas-postgres psql -U nivas -d monetization "
              "-c \"delete from placements\"")
        return summarise()

    print(f"  ...using {city}, whose home page is still available")
    promoted = create_listing(api, "Spacious", city, 3)
    _, promoted_detail = api.get(f"/api/v1/properties/{promoted}")
    check(promoted_detail.get("title") == listing_title("Spacious", promoted_detail.get("bedrooms") or 0,
                                                         promoted_detail.get("city") or ""),
          "the takeover listing's title matches its bedrooms and city", f"got {promoted_detail.get('title')}")
    publish(api, promoted, patience_seconds=30)
    check(wait_until_indexed(api, promoted),
          "the promoted listing reached the search index")

    _, before = api.get("/api/v1/home/" + city)
    check(not before["takeover"], "the city page starts un-taken-over")

    status, order = pay(api, args.secret, "AUDIENCE_MAXIMIZER", promoted, city)
    check(status == 201, "the maximizer was purchased", f"got {status}: {order}")

    after = eventually(lambda: (lambda h: h if h.get("takeover") else None)(
        api.get("/api/v1/home/" + city)[1])) or {"takeover": False, "sections": []}
    check(after["takeover"], "the city page is now a takeover")
    check(any(s["id"] == "takeover" for s in after["sections"]),
          "and renders a takeover section")

    hero = next((s for s in after["sections"] if s["id"] == "takeover"), None)
    check(hero and hero["listings"] and hero["listings"][0]["id"] == promoted,
          "showing the listing that paid for it")
    check(hero and hero["kind"] == "PROMOTED",
          "labelled as promoted, not as an editorial pick")

    # -------------------------------------------------------- sold out now
    print("\nThe inventory is genuinely exclusive")
    _, packages = api.get("/api/v1/packages?" + urllib.parse.urlencode({"city": city}))
    maximizer = next(p for p in packages if p["code"] == "AUDIENCE_MAXIMIZER")
    check(maximizer["freeSlots"].get("CITY_HOME_HERO") == 0,
          "the hero reports zero free slots")

    status, body = checkout(api, {"packageCode": "AUDIENCE_MAXIMIZER", "propertyId": promoted,
                                  "listingId": promoted, "city": city})
    check(status == 409, f"a second maximizer for {city} is refused",
          f"got {status}: {body}")

    # ------------------------------------------------------- webhook rules
    print("\nWebhook handling")
    status, fresh = checkout(api, {"packageCode": "LISTING_25"})

    body = webhook_body(gateway_order_id(fresh))
    signature = sign(body, args.secret)

    _, first = api.post("/api/v1/payments/webhook", raw_body=body,
                        headers={"X-Nivas-Signature": signature})
    check(first.get("fulfilled") is True, "a correctly signed webhook fulfils the order",
          f"response was {first}")

    _, replay = api.post("/api/v1/payments/webhook", raw_body=body,
                         headers={"X-Nivas-Signature": signature})
    check(replay.get("fulfilled") is False,
          "the identical webhook replayed does not fulfil twice", f"response was {replay}")

    status, forged = checkout(api, {"packageCode": "LISTING_5"})
    bad = webhook_body(gateway_order_id(forged))
    status, rejected = api.post("/api/v1/payments/webhook", raw_body=bad,
                                headers={"X-Nivas-Signature": "0" * 64})
    # DEC-63: 401 invalid_signature (the provider retries); a stack older than BE2-08 answered 200 unfulfilled.
    check(status == 401 and (rejected or {}).get("code") == "invalid_signature",
          "a wrongly signed webhook is refused with 401 invalid_signature", f"HTTP {status}, response was {rejected}")

    _, ent = api.get("/api/v1/me/entitlements")
    check(ent["packageCode"] == "LISTING_25",
          "the forged webhook did not downgrade or grant anything")

    return summarise()


def summarise() -> int:
    passed = sum(1 for ok, _ in results if ok)
    total = len(results)
    print("\n" + "=" * 60)
    print(f"{passed}/{total} checks passed")
    if passed < total:
        print("\nFailed:")
        for ok, description in results:
            if not ok:
                print(f"  - {description}")
    print("=" * 60)
    return 0 if passed == total else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
