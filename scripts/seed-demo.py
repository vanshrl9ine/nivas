#!/usr/bin/env python3
"""
Populates a running Nivas instance with demo data.

    python3 scripts/seed-demo.py

Deliberately talks to the public HTTP API rather than writing to Postgres
directly. Two reasons:

  * A direct INSERT would produce listings that exist but were never published
    through the state machine, so no outbox event is ever written and nothing
    reaches the search index. The app would look broken in exactly the way this
    architecture exists to prevent.
  * Going through the API means this doubles as an end-to-end smoke test. If the
    outbox relay, Kafka consumer or Elasticsearch mapping is broken, the
    "waiting for the index" step below says so instead of leaving you to
    discover it in the UI.

Fixtures and guards (QA1-D):

    python3 scripts/seed-demo.py --fixtures-only --seo-fixtures --placement-fixtures
    python3 scripts/seed-demo.py --base-url https://staging.example --allow-remote

  * A non-local --base-url needs --allow-remote; a URL on $NIVAS_PROD_HOST is always refused.
    Both checks run before the first request.
  * --seo-fixtures / --placement-fixtures create fixed listing sets under two fixture sellers and write
    their ids, refs and slugs to --fixtures-out ($NIVAS_RUN_DIR/fixtures.json). Re-running creates nothing.
  * --lifecycle-jobs runs the ADMIN non-production job triggers (T-27) with the contract admin account.

Standard library only, so there is nothing to install.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import random
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

sys.path.insert(0, str(Path(__file__).resolve().parent / "contract"))
from nivas_contract import testdata  # noqa: E402

DEFAULT_BASE_URL = "http://localhost:8080"

# Fixed seed so re-running produces the same catalogue. Debugging "why does this
# listing rank above that one" is impossible if the data changes every run.
random.seed(20260731)

OWNER = {
    "email": "owner@nivas.demo",
    "password": "demo-password-1234",
    "fullName": "Priya Sharma",
    "phone": "+919876543210",
    "role": "OWNER",
}

# A second seller: the biggest plan allows 25 live listings, and the demo
# catalogue is larger than that, so the listings are split between two sellers,
# each on a paid plan bought through the real checkout.
AGENT = {
    "email": "agent@nivas.demo",
    "password": "demo-password-1234",
    "fullName": "Rahul Verma",
    "phone": "+919898989898",
    "role": "AGENT",
}

# Must match nivas.payments.webhook-secret (the mock gateway's dev default).
WEBHOOK_SECRET = "dev-only-webhook-secret-change-me"
PLAN = "LISTING_25"
PLAN_SIZE = 25

SEEKER = {
    "email": "seeker@nivas.demo",
    "password": "demo-password-1234",
    "fullName": "Arjun Mehta",
    "phone": "+919812345678",
    "role": "SEEKER",
}

# Stable Unsplash photo ids, so the same listing always gets the same photos.
PHOTOS = [
    "photo-1522708323590-d24dbb6b0267",
    "photo-1560448204-e02f11c3d0e2",
    "photo-1502672260266-1c1ef2d93688",
    "photo-1493809842364-78817add7ffb",
    "photo-1484154218962-a197022b5858",
    "photo-1512917774080-9991f1c4c750",
    "photo-1567496898669-ee935f5f647a",
    "photo-1600596542815-ffad4c1539a9",
    "photo-1600585154340-be6161a56a0c",
    "photo-1600607687939-ce8a6c25118c",
]

AMENITY_POOL = [
    "PARKING", "LIFT", "POWER_BACKUP", "SECURITY", "GYM", "SWIMMING_POOL",
    "CLUBHOUSE", "PARK", "GAS_PIPELINE", "WATER_SUPPLY_24X7",
    "RAIN_WATER_HARVESTING", "VASTU_COMPLIANT", "PET_FRIENDLY", "GATED_COMMUNITY",
]

# Rough per-city rent for a 2 BHK, used to scale everything else. Made up, but
# in the right order of magnitude so price filters and facets behave sensibly.
CITY_RENT_BASE = {
    "Bengaluru": 38_000,
    "Mumbai": 72_000,
    "Delhi": 42_000,
    "Gurugram": 45_000,
    "Noida": 30_000,
    "Hyderabad": 32_000,
    "Pune": 30_000,
    "Chennai": 28_000,
}

RESIDENTIAL_TYPES = ["APARTMENT", "INDEPENDENT_HOUSE", "VILLA", "STUDIO", "PENTHOUSE"]
FURNISHINGS = ["UNFURNISHED", "SEMI_FURNISHED", "FULLY_FURNISHED"]

ADJECTIVES = ["Bright", "Spacious", "Quiet", "Modern", "Airy", "Well-kept", "Sunlit", "Roomy"]
FEATURES = [
    "with a large balcony", "near the metro", "in a gated community",
    "with covered parking", "overlooking the park", "on a high floor",
    "with a modular kitchen", "close to the tech park",
]


class ApiError(RuntimeError):
    def __init__(self, status: int, body: str, path: str):
        super().__init__(f"{status} on {path}: {body[:400]}")
        self.status = status
        self.body = body


@dataclass
class Client:
    base_url: str
    access_token: str | None = None
    refresh_token: str | None = None

    def request(
        self,
        method: str,
        path: str,
        body: Any = None,
        anonymous: bool = False,
        headers: dict[str, str] | None = None,
    ) -> Any:
        url = f"{self.base_url}{path}"
        data = json.dumps(body).encode() if body is not None else None

        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/json")
        if data is not None:
            request.add_header("Content-Type", "application/json")
        if self.access_token and not anonymous:
            request.add_header("Authorization", f"Bearer {self.access_token}")
        for key, value in (headers or {}).items():
            request.add_header(key, value)

        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                raw = response.read().decode()
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as error:
            raise ApiError(error.code, error.read().decode(errors="replace"), path) from None
        except urllib.error.URLError as error:
            raise RuntimeError(
                f"Could not reach the API at {self.base_url} ({error.reason}).\n"
                f"Start it with:\n"
                f"  docker compose -f infra/docker-compose.yml --profile apps up -d --build"
            ) from None

    def get(self, path: str, **kwargs) -> Any:
        return self.request("GET", path, **kwargs)

    def post(self, path: str, body: Any = None, **kwargs) -> Any:
        return self.request("POST", path, body, **kwargs)

    def patch(self, path: str, body: Any = None, **kwargs) -> Any:
        return self.request("PATCH", path, body, **kwargs)

    def post_raw(self, path: str, raw: str, headers: dict[str, str]) -> Any:
        """Posts an exact body: a webhook signature covers the bytes, not the JSON."""
        request = urllib.request.Request(f"{self.base_url}{path}", data=raw.encode(), method="POST")
        request.add_header("Content-Type", "application/json")
        for key, value in headers.items():
            request.add_header(key, value)
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                text = response.read().decode()
                return json.loads(text) if text else None
        except urllib.error.HTTPError as error:
            raise ApiError(error.code, error.read().decode(errors="replace"), path) from None


def log(message: str) -> None:
    print(message, flush=True)


def wait_for_api(client: Client, timeout_seconds: int = 90) -> None:
    log(f"Waiting for the API at {client.base_url} …")
    deadline = time.monotonic() + timeout_seconds

    while time.monotonic() < deadline:
        try:
            health = client.get("/actuator/health", anonymous=True)
            if health and health.get("status") == "UP":
                log("  API is up.")
                return
            log(f"  status={health.get('status') if health else 'unknown'}, retrying …")
        except Exception:
            pass
        time.sleep(2)

    raise RuntimeError(
        "The API did not report UP in time. Check that Postgres, Redis, "
        "Elasticsearch and Kafka are all running."
    )


def sign_in(client: Client, account: dict) -> dict:
    """Registers the account, or logs in if a previous run already created it."""
    try:
        tokens = client.post("/api/v1/auth/register", account, anonymous=True)
        log(f"  registered {account['email']}")
    except ApiError as error:
        if error.status != 409:
            raise
        tokens = client.post(
            "/api/v1/auth/login",
            {"email": account["email"], "password": account["password"]},
            anonymous=True,
        )
        log(f"  signed in as {account['email']} (already existed)")

    client.access_token = tokens["accessToken"]
    client.refresh_token = tokens["refreshToken"]
    return tokens["user"]


def stub_messages(sms_stub: str, phone: str) -> list[dict]:
    url = f"{sms_stub.rstrip('/')}/__requests?" + urllib.parse.urlencode({"to": phone})
    with urllib.request.urlopen(url, timeout=10) as response:
        return json.loads(response.read().decode() or "[]")


def verify_phone(client: Client, account: dict, sms_stub: str) -> bool:
    """DEC-64: a seller's number is revealed only once it is OTP-verified. The code comes from the SMS stub."""
    me = client.get("/api/v1/auth/me") or {}
    if me.get("phoneVerified"):
        log(f"  {account['email']}: phone already verified")
        return True
    phone = account["phone"]
    try:
        before = len(stub_messages(sms_stub, phone))
        client.post("/api/v1/auth/me/phone/request", {"phone": phone})
        deadline = time.monotonic() + 20
        code = None
        while code is None and time.monotonic() < deadline:
            for message in stub_messages(sms_stub, phone)[before:]:
                found = re.findall(r"\b(\d{6})\b", message.get("body") or "")
                code = found[-1] if found else code
            if code is None:
                time.sleep(0.5)
        if code is None:
            log(f"  {account['email']}: no code reached the SMS stub (is the stack sending through it?)")
            return False
        client.post("/api/v1/auth/me/phone/verify", {"phone": phone, "code": code})
        log(f"  {account['email']}: phone verified")
        return True
    except (ApiError, OSError, ValueError) as error:
        log(f"  {account['email']}: phone not verified ({error})")
        return False


def load_localities(client: Client) -> dict[str, list[dict]]:
    cities = client.get("/api/v1/localities/cities", anonymous=True)
    if not cities:
        raise RuntimeError(
            "No localities found. The V2 seed migration should have created them — "
            "check that Flyway ran against this database."
        )

    by_city: dict[str, list[dict]] = {}
    for city in cities:
        localities = client.get(f"/api/v1/localities?city={urllib.parse.quote(city)}", anonymous=True)
        if localities:
            by_city[city] = localities
    return by_city


def build_listing(locality: dict, index: int) -> dict:
    city = locality["city"]
    listing_type = "RENT" if index % 3 != 0 else "SALE"
    property_type = random.choice(RESIDENTIAL_TYPES)

    bedrooms = 0 if property_type == "STUDIO" else random.choice([1, 2, 2, 3, 3, 4])
    carpet_area = 380 if bedrooms == 0 else 420 + bedrooms * random.randint(260, 340)

    base_rent = CITY_RENT_BASE.get(city, 30_000)
    # Scale off the 2 BHK baseline, then jitter so prices are not suspiciously round.
    rent = base_rent * (0.55 + 0.28 * max(bedrooms, 1)) * random.uniform(0.82, 1.25)
    if property_type in ("VILLA", "PENTHOUSE"):
        rent *= 1.8

    if listing_type == "RENT":
        price = round(rent / 500) * 500
        deposit = price * random.choice([2, 3, 6])
        maintenance = round(random.uniform(1500, 6000) / 500) * 500
    else:
        # Very roughly 250x monthly rent, which is the right ballpark for India.
        price = round(rent * 250 / 100_000) * 100_000
        deposit = None
        maintenance = round(random.uniform(2000, 8000) / 500) * 500

    # Scatter listings around the locality centroid so geo-radius search has
    # something to actually discriminate between. ~0.02 deg is roughly 2 km.
    latitude = (locality.get("latitude") or 12.97) + random.uniform(-0.02, 0.02)
    longitude = (locality.get("longitude") or 77.59) + random.uniform(-0.02, 0.02)

    bedroom_label = "Studio" if bedrooms == 0 else f"{bedrooms} BHK"
    title = (
        f"{random.choice(ADJECTIVES)} {bedroom_label} "
        f"{random.choice(FEATURES)} in {locality['name']}"
    )

    photo_count = random.randint(3, 5)
    start = (index * 3) % len(PHOTOS)
    photos = [PHOTOS[(start + offset) % len(PHOTOS)] for offset in range(photo_count)]

    total_floors = random.randint(4, 22)

    return {
        "title": title[:180],
        "description": (
            f"A {bedroom_label.lower()} {property_type.replace('_', ' ').lower()} in "
            f"{locality['name']}, {city}. {random.choice(FEATURES).capitalize()}, "
            f"with good access to shops, schools and public transport. "
            f"Carpet area {carpet_area} sq.ft."
        ),
        "listingType": listing_type,
        "propertyType": property_type,
        "price": price,
        "maintenanceMonthly": maintenance,
        "securityDeposit": deposit,
        "priceNegotiable": random.random() < 0.4,
        "bedrooms": bedrooms,
        "bathrooms": max(1, bedrooms),
        "balconies": random.randint(0, 2),
        "furnishing": random.choice(FURNISHINGS),
        "carpetAreaSqft": carpet_area,
        "builtUpAreaSqft": int(carpet_area * random.uniform(1.15, 1.3)),
        "floorNumber": random.randint(0, total_floors),
        "totalFloors": total_floors,
        "ageYears": random.randint(0, 18),
        "localityId": locality["id"],
        "addressLine": f"{random.randint(1, 220)}, {locality['name']} Main Road",
        "city": city,
        "state": locality["state"],
        # PM-SEEKER-04: the city's pincode (a random one put Mumbai homes in Gujarat). The two draws stay, so the
        # fixed-seed catalogue keeps every other value it had.
        "pincode": (random.randint(110, 590), random.randint(100, 999)) and CITY_PINCODES.get(city, "560034"),
        "latitude": round(latitude, 6),
        "longitude": round(longitude, 6),
        "amenities": sorted(random.sample(AMENITY_POOL, random.randint(3, 8))),
        "images": [
            {"url": f"https://images.unsplash.com/{photo}", "caption": None}
            for photo in photos
        ],
    }


def ensure_plan(client: Client, secret: str) -> None:
    """
    Buys the seller a paid plan unless they already have one, through the same
    path a real purchase takes: checkout, then a signed payment webhook. The
    free plan allows a single live listing, which is no catalogue at all.
    """
    current = client.get("/api/v1/me/entitlements")
    if current and current.get("listingsAllowed", 0) >= PLAN_SIZE:
        log(f"  already on {current.get('packageCode')}")
        return
    try:
        order = client.post("/api/v1/checkout", {"packageCode": PLAN})
    except ApiError as error:
        if error.status == 409 and "paid_plans_disabled" in error.body:
            raise RuntimeError(
                "Checkout refused with 409 paid_plans_disabled: this stack runs monetization with "
                "NIVAS_PAID_PLANS_ENABLED=false (DEC-04). Seeding buys plans through the mock gateway, so start "
                "monetization with NIVAS_PAID_PLANS_ENABLED=true (local, CI and the demo stack only).") from None
        raise
    gateway_order_id = order.get("gatewayOrderId") or (order.get("gateway") or {}).get("gatewayOrderId")
    body = json.dumps({
        "id": f"evt_seed_{uuid.uuid4().hex[:16]}",
        "event": "payment.captured",
        "payload": {"payment": {"entity": {
            "id": f"pay_seed_{uuid.uuid4().hex[:12]}",
            "order_id": gateway_order_id,
        }}},
    })
    signature = hmac.new(secret.encode(), body.encode(), hashlib.sha256).hexdigest()
    client.post_raw("/api/v1/payments/webhook", body, {"X-Nivas-Signature": signature})
    log(f"  bought {PLAN} (order {order['orderId']})")


def publish(client: Client, property_id: str, patience_seconds: float = 0) -> None:
    """
    DRAFT -> PENDING_REVIEW -> ACTIVE. The state machine forbids skipping.

    Right after a purchase the listing service may not have heard about the new
    plan yet (it arrives as an event), so a quota refusal is retried for up to
    patience_seconds.
    """
    client.patch(f"/api/v1/properties/{property_id}/status", {"status": "PENDING_REVIEW"})
    deadline = time.monotonic() + patience_seconds
    while True:
        try:
            client.patch(f"/api/v1/properties/{property_id}/status", {"status": "ACTIVE"})
            return
        except ApiError as error:
            if error.status != 409 or time.monotonic() >= deadline:
                raise
            time.sleep(1)


def wait_for_index(client: Client, expected: int, timeout_seconds: int = 120) -> int:
    """
    Polls search until the index catches up.

    This is the step that proves the pipeline: a listing only appears here after
    its outbox row has been relayed to Kafka, consumed, and projected into
    Elasticsearch. If it never arrives, the failure is in one of those hops.
    """
    log(f"Waiting for the search index to reach {expected} listings …")
    deadline = time.monotonic() + timeout_seconds
    seen = 0

    while time.monotonic() < deadline:
        try:
            response = client.get("/api/v1/search?size=1", anonymous=True)
            seen = response["results"]["totalElements"]
            if seen >= expected:
                log(f"  indexed {seen} listings.")
                return seen
            log(f"  {seen}/{expected} …")
        except ApiError as error:
            if error.status == 429:
                # The search endpoint is rate limited; back off rather than
                # hammering it and reporting a false failure.
                log("  rate limited, backing off …")
                time.sleep(10)
                continue
            raise
        time.sleep(3)

    log(
        f"  WARNING: only {seen}/{expected} listings were indexed within "
        f"{timeout_seconds}s.\n"
        f"  The outbox relay or the Kafka consumer may be stuck. Check:\n"
        f"    curl -s localhost:8082/actuator/metrics/nivas.outbox.failed   # listing-service relay\n"
        f"    docker compose -f infra/docker-compose.yml logs listing-service search-service kafka"
    )
    return seen


# --------------------------------------------------------------------------------------------- fixtures
# Fixed listing sets for SEO checks (--seo-fixtures) and the placement UAT (--placement-fixtures), QA1-D.
# Two dedicated sellers keep them apart from the catalogue and its quotas. Every fixture is found again by its
# exact title on a re-run, so running twice creates nothing new. Titles are built from the fixture's own fields.

FIXTURE_SELLERS = {
    "owner": {"email": "fixture-owner@nivas.demo", "password": "demo-password-1234",
              "fullName": "Kavya Rao", "phone": "+919000000201", "role": "OWNER"},
    "agent": {"email": "fixture-agent@nivas.demo", "password": "demo-password-1234",
              "fullName": "Sanjay Kulkarni", "phone": "+919000000202", "role": "AGENT"},
}
FIXTURE_AGENCY = {"agencyName": "Kulkarni Realty", "agentReraNumber": "PRM/KA/RERA/1251/310/AG/221104/003456",
                  "agentReraState": "KA"}

# One real pincode per city, so a listing's pincode always belongs to its city.
CITY_PINCODES = {
    "Bengaluru": "560034", "Mumbai": "400050", "Pune": "411045", "Hyderabad": "500081", "Chennai": "600096",
    "Gurugram": "122002", "Noida": "201301", "Delhi": "110017",
}

TYPE_WORDS = {"APARTMENT": "apartment", "PENTHOUSE": "penthouse", "VILLA": "villa",
              "INDEPENDENT_HOUSE": "independent house", "STUDIO": "studio"}

# code, seller, city, locality (name, or #n for the n-th locality of the city), listing type, property type,
# bedrooms, price, adjective (keeps titles unique), extras
SEO_FIXTURES = [
    ("S1", "owner", "Bengaluru", "Indiranagar", "RENT", "APARTMENT", 2, 42000, "Sunny", {}),
    ("S2", "owner", "Bengaluru", "Jayanagar", "SALE", "APARTMENT", 3, 14500000, "Corner", {}),
    ("S3", "agent", "Bengaluru", "Whitefield", "RENT", "APARTMENT", 2, 36000, "Breezy", {}),
    ("S4", "agent", "Bengaluru", "Hebbal", "SALE", "VILLA", 4, 32500000, "Garden", {}),
    ("S5", "owner", "Mumbai", "#0", "RENT", "APARTMENT", 1, 55000, "Compact", {}),
    ("S6", "owner", "Mumbai", "#1", "SALE", "APARTMENT", 2, 27500000, "Renovated", {}),
    ("S7", "agent", "Mumbai", "#2", "RENT", "APARTMENT", 2, 78000, "Furnished", {}),
    ("S8", "agent", "Mumbai", "#3", "SALE", "APARTMENT", 3, 41000000, "Sea-view", {}),
    # The locality changes after publish, so the slug changes and the old URL must redirect.
    ("S9", "owner", "Bengaluru", "Indiranagar", "RENT", "APARTMENT", 2, 39000, "Leafy", {"moveTo": "HSR Layout"}),
    # Published, then closed: the 410 fixture (pass its ref as --gone-ref to the contract checks and smoke).
    ("S10", "owner", "Bengaluru", "Marathahalli", "RENT", "APARTMENT", 2, 30000, "Tidy", {"close": True}),
]
# The fixture owner's listings in one locality with the same type and bedrooms are priced more than 5 % apart
# (2 BHK 36/40/44k, 3 BHK 47/58/62/66/70/74k): closer ones are refused as duplicate_own_listing (DEC-99 c).
# P1-P3 also stay under the UAT's maxPrice of 45,000 (scripts/uat/placements.py MATCHING), and a live fixture
# whose price differs from this table is repriced in place (ensure_fixture).
PLACEMENT_FIXTURES = [
    # P1-P3: what the UAT buys BOOST_SEARCH / BOOST_LOCALITY for (scope bengaluru / bengaluru-koramangala).
    ("P1", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 40000, "Bright", {}),
    ("P2", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 36000, "Calm", {}),
    ("P3", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 44000, "Roomy", {}),
    # V1-V6 are the pages viewed in UAT-159, with P1 holding CONQUEST (P1: owner, rent, 2 BHK, 40k, Bengaluru).
    # Only V1 matches (same city and type, FLAT group, bedrooms +-1, price +-25 %, another seller); V2-V6 each
    # break one rule, so P1 must not be on their rail.
    ("V1", "agent", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 36000, "Neat", {}),
    ("V2", "agent", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 60000, "Premium", {}),   # price
    ("V3", "agent", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 4, 42000, "Wide", {}),      # bedrooms
    ("V4", "agent", "Bengaluru", "Koramangala", "SALE", "APARTMENT", 2, 9500000, "Quiet", {}),   # listing type
    ("V5", "agent", "Pune", "#2", "RENT", "APARTMENT", 2, 38000, "Airy", {}),                   # city
    # V6 still matches P1 on every rule but the seller (bedrooms 3 is within +-1; 40k is within 47k +-25 %).
    ("V6", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 47000, "Rooftop", {}),   # P1's seller
    # C1-C5: Koramangala 3 BHK comparables, so price-outlier rules have a market to compare with.
    ("C1", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 58000, "Family", {}),
    ("C2", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 70000, "Spacious", {}),
    ("C3", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 62000, "Elegant", {}),
    ("C4", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 74000, "Modern", {}),
    ("C5", "owner", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 3, 66000, "Grand", {}),
    # A1: the agent listing with agency and RERA details.
    ("A1", "agent", "Bengaluru", "Koramangala", "RENT", "APARTMENT", 2, 43000, "Managed",
     {"reraId": "PRM/KA/RERA/1251/309/PR/230512/006789"}),
    # X1-X2: the fixture owner has >= 3 live listings in Bengaluru and < 3 in Pune.
    ("X1", "owner", "Pune", "#0", "RENT", "APARTMENT", 2, 25000, "Cosy", {}),
    ("X2", "owner", "Pune", "#1", "RENT", "APARTMENT", 2, 27000, "Cheerful", {}),
]


def fixture_locality(by_city: dict[str, list[dict]], city: str, name: str) -> dict:
    localities = sorted(by_city.get(city) or [], key=lambda l: l["name"])
    if not localities:
        raise RuntimeError(f"No localities for {city}: fixtures need the seeded localities.")
    if name.startswith("#"):
        return localities[int(name[1:]) % len(localities)]
    for locality in localities:
        if locality["name"].lower() == name.lower():
            return locality
    raise RuntimeError(f"No locality {name!r} in {city}.")


def fixture_title(adjective: str, bedrooms: int, property_type: str, listing_type: str, locality: dict) -> str:
    kind = TYPE_WORDS.get(property_type, "home")
    deal = "for rent" if listing_type == "RENT" else "for sale"
    return f"{adjective} {bedrooms} BHK {kind} {deal} in {locality['name']}, {locality['city']}"


def fixture_body(spec: tuple, locality: dict) -> dict:
    code, _, city, _, listing_type, property_type, bedrooms, price, adjective, extras = spec
    carpet = 420 + bedrooms * 300
    body = {
        "title": fixture_title(adjective, bedrooms, property_type, listing_type, locality),
        "description": (f"A {bedrooms} BHK {TYPE_WORDS.get(property_type, 'home')} in {locality['name']}, {city}, "
                        f"close to shops, schools and public transport. Carpet area {carpet} sq.ft."),
        "listingType": listing_type, "propertyType": property_type, "price": price,
        "maintenanceMonthly": 3000, "securityDeposit": price * 3 if listing_type == "RENT" else None,
        "priceNegotiable": False, "bedrooms": bedrooms, "bathrooms": max(1, bedrooms), "balconies": 1,
        "furnishing": "SEMI_FURNISHED", "carpetAreaSqft": carpet, "builtUpAreaSqft": int(carpet * 1.2),
        "floorNumber": 3, "totalFloors": 10, "ageYears": 5,
        "localityId": locality["id"], "addressLine": f"{10 + len(code)}, {locality['name']} Main Road",
        "city": city, "state": locality["state"], "pincode": CITY_PINCODES.get(city, "560034"),
        "latitude": locality.get("latitude"), "longitude": locality.get("longitude"),
        "amenities": ["LIFT", "PARKING", "POWER_BACKUP", "SECURITY"],
        "images": [{"url": f"https://images.unsplash.com/{PHOTOS[(i + len(code)) % len(PHOTOS)]}",
                    "caption": None} for i in range(4)],
    }
    if extras.get("reraId"):
        body["reraId"] = extras["reraId"]
    return body


def my_listings(client: Client) -> dict[str, dict]:
    """The seller's listings by exact title (every page of /properties/mine)."""
    found: dict[str, dict] = {}
    for page in range(20):
        result = client.get(f"/api/v1/properties/mine?size=100&page={page}") or {}
        for item in result.get("content") or []:
            found.setdefault(item.get("title"), item)
        if not result.get("hasNext"):
            break
    return found


def _price(listing: dict) -> float | None:
    value = listing.get("price")
    try:
        return None if value is None else float(value)
    except (TypeError, ValueError):
        return None


def ensure_fixture(client: Client, spec: tuple, by_city: dict, existing: dict[str, dict]) -> dict:
    code, seller, city, locality_name, *_rest = spec
    extras = spec[-1]
    locality = fixture_locality(by_city, city, locality_name)
    body = fixture_body(spec, locality)
    moved_to = fixture_locality(by_city, city, extras["moveTo"]) if extras.get("moveTo") else None
    moved_title = fixture_title(spec[8], spec[6], spec[5], spec[4], moved_to) if moved_to else None
    # A moved fixture is found again by the title it has after the move (PM-SEEKER-04), or by its first one.
    current = existing.get(moved_title) if moved_title else None
    current = current or existing.get(body["title"])
    created = current is None
    if created:
        current = client.post("/api/v1/properties", body)
        current.setdefault("status", "DRAFT")
    listing_id = current["id"]
    status = current.get("status")
    if not created and status in ("DRAFT", "PENDING_REVIEW"):
        # A fixture an earlier run could not publish takes the table's current values first.
        client.request("PUT", f"/api/v1/properties/{listing_id}", body)
    elif not created and status == "ACTIVE" and not extras and _price(current) != _price(body):
        # A live fixture from an older table is repriced, so the placement UAT's price filters still match.
        client.request("PUT", f"/api/v1/properties/{listing_id}", body)
    if status in ("DRAFT", "PENDING_REVIEW"):
        if status == "DRAFT":
            client.patch(f"/api/v1/properties/{listing_id}/status", {"status": "PENDING_REVIEW"})
        deadline = time.monotonic() + 30
        while True:
            try:
                client.patch(f"/api/v1/properties/{listing_id}/status", {"status": "ACTIVE"})
                break
            except ApiError as error:
                if error.status != 409 or time.monotonic() >= deadline:
                    raise
                time.sleep(1)
        status = "ACTIVE"
    if moved_to and status == "ACTIVE":
        target = moved_to
        manage = client.get(f"/api/v1/properties/{listing_id}/manage") or {}
        now = manage.get("localityId") or (manage.get("locality") or {}).get("id")
        if now != target["id"] or manage.get("title") != moved_title:
            # The title and description move too: "in Indiranagar" on an HSR Layout listing is wrong public copy.
            moved = dict(body, localityId=target["id"], latitude=target.get("latitude"),
                         longitude=target.get("longitude"), addressLine=f"12, {target['name']} Main Road",
                         title=moved_title, description=fixture_body(spec, target)["description"])
            client.request("PUT", f"/api/v1/properties/{listing_id}", moved)
        locality = target
        body["title"] = moved_title
    if extras.get("close") and status not in ("ARCHIVED", "SOLD", "RENTED", "EXPIRED"):
        client.request("DELETE", f"/api/v1/properties/{listing_id}")
        status = "ARCHIVED"
    manage = client.get(f"/api/v1/properties/{listing_id}/manage") or {}
    return {"code": code, "id": listing_id, "ref": manage.get("ref"), "slug": manage.get("slug"),
            "title": body["title"], "city": city, "locality": locality["name"], "seller": seller,
            "status": manage.get("status") or status, "created": created}


# The first digits a pincode in each city starts with (PM-SEEKER-04).
PIN_PREFIXES = {"Bengaluru": "56", "Mumbai": "40", "Pune": "41", "Hyderabad": "50", "Chennai": "60",
                "Gurugram": "12", "Noida": "201", "Delhi": "11"}
UPSERT_FIELDS = ("title", "description", "listingType", "propertyType", "price", "maintenanceMonthly",
                 "securityDeposit", "priceNegotiable", "availableFrom", "bedrooms", "bathrooms", "balconies",
                 "furnishing", "carpetAreaSqft", "builtUpAreaSqft", "floorNumber", "totalFloors", "ageYears",
                 "addressLine", "city", "state", "pincode", "latitude", "longitude", "reraId", "addressVisibility",
                 "contactPreference", "conquestOptOut", "possessionStatus", "tenantPreference", "facing", "amenities")


def upsert_from_manage(manage: dict) -> dict:
    """The PUT body (UpsertPropertyRequest) that leaves a listing as its manage view shows it."""
    body = {k: manage[k] for k in UPSERT_FIELDS if k in manage}
    body["localityId"] = manage.get("localityId") or (manage.get("locality") or {}).get("id")
    body["images"] = [{k: i.get(k) for k in ("url", "caption", "width", "height", "mediaId") if i.get(k) is not None}
                      for i in sorted(manage.get("images") or [], key=lambda i: i.get("position") or 0)]
    return body


def repair_pincodes(base_url: str) -> int:
    """Give every live catalogue listing whose pincode is not its city's the city's pincode, in place (same id,
    ref and slug). An edit of a live listing passes the publish checks; a refusal is reported and leaves it."""
    failures = 0
    for account in (OWNER, AGENT):
        client = Client(base_url)
        sign_in(client, account)
        for page in range(20):
            result = client.get(f"/api/v1/properties/mine?size=100&page={page}") or {}
            for item in result.get("content") or []:
                if item.get("status") != "ACTIVE":
                    continue
                manage = client.get(f"/api/v1/properties/{item['id']}/manage") or {}
                city, pin = manage.get("city"), str(manage.get("pincode") or "")
                if city not in PIN_PREFIXES or pin.startswith(PIN_PREFIXES[city]):
                    continue
                body = upsert_from_manage(manage)
                body["pincode"] = CITY_PINCODES[city]
                try:
                    client.request("PUT", f"/api/v1/properties/{item['id']}", body)
                    log(f"  {manage.get('ref')} {city}: pincode {pin} -> {CITY_PINCODES[city]}")
                except ApiError as error:
                    failures += 1
                    log(f"  {manage.get('ref')} {city}: pincode {pin} NOT repaired: HTTP {error.status}")
            if not result.get("hasNext"):
                break
    return failures


def empty_registry_city(client: Client) -> str | None:
    """A registry city with no live listing (for the 'not in {City} yet' check), if the stack has one."""
    names: list[str] = []
    for path in ("/api/v1/places/cities", "/api/v1/localities/cities"):
        try:
            cities = client.get(path, anonymous=True) or []
        except ApiError:
            continue
        if isinstance(cities, dict):
            cities = cities.get("cities") or cities.get("content") or []
        names = [c.get("name") if isinstance(c, dict) else c for c in cities]
        if names:
            break
    for name in names:
        try:
            result = client.get(f"/api/v1/search?city={urllib.parse.quote(str(name))}&size=1", anonymous=True)
        except ApiError:
            continue
        if result and (result.get("results") or {}).get("totalElements") == 0:
            return name
    return None


# Lifecycle jobs an ADMIN can run now outside production (T-27; 404 in production and before the owning ticket).
LIFECYCLE_JOBS = [
    ("listing expiry and expiring-soon", "/api/v1/admin/listings/jobs/expiry/run", "BE1-19"),
    ("plan expiry", "/api/v1/admin/billing/jobs/plan-expiry/run", "BE2-22"),
    ("pending order expiry", "/api/v1/admin/billing/jobs/order-expiry/run", "BE2-19"),
    ("weekly seller digest", "/api/v1/analytics/admin/jobs/weekly-digest/run", "BE2-28"),
]


def run_lifecycle_jobs(base_url: str, email: str, password: str) -> dict[str, int]:
    """
    Runs the non-production job triggers as ADMIN, so fixtures that are due (expiring, expired, plan ending)
    produce their messages now. No SQL: dates move only through what the API itself allows.
    """
    admin = Client(base_url)
    tokens = admin.post("/api/v1/auth/login", {"email": email, "password": password}, anonymous=True)
    admin.access_token = tokens["accessToken"]
    log("\nLifecycle jobs (ADMIN, non-production)")
    statuses: dict[str, int] = {}
    for name, path, ticket in LIFECYCLE_JOBS:
        try:
            admin.post(path)
            statuses[path] = 202
            log(f"  ran {name}")
        except ApiError as error:
            statuses[path] = error.status
            hint = f" (not built yet: {ticket})" if error.status == 404 else ""
            log(f"  {name}: {error.status}{hint}")
    return statuses


def seed_fixtures(base_url: str, secret: str, sets: list[str], out: Path) -> dict:
    specs = (SEO_FIXTURES if "seo" in sets else []) + (PLACEMENT_FIXTURES if "placement" in sets else [])
    started = time.monotonic()
    clients = {role: Client(base_url) for role in FIXTURE_SELLERS}
    log("\nFixture sellers")
    for role, client in clients.items():
        sign_in(client, FIXTURE_SELLERS[role])
        ensure_plan(client, secret)
    if "placement" in sets:
        try:
            clients["agent"].patch("/api/v1/auth/me/profile", FIXTURE_AGENCY)
            log("  agent profile carries agency and RERA")
        except ApiError as error:
            log(f"  agent profile not updated ({error.status}): PATCH /auth/me/profile arrives with BE3-16")
    by_city = load_localities(clients["owner"])
    existing = {role: my_listings(client) for role, client in clients.items()}
    log(f"\nFixtures ({', '.join(sets)})")
    results = []
    for spec in specs:
        role = spec[1]
        try:
            result = ensure_fixture(clients[role], spec, by_city, existing[role])
        except ApiError as error:
            log(f"  {spec[0]:4} FAILED: {error}")
            results.append({"code": spec[0], "error": str(error)})
            continue
        log(f"  {result['code']:4} {'created' if result['created'] else 'exists '} {result['status']:9} "
            f"{result['ref'] or '-':8} {result['title']}")
        results.append(result)
    manifest = {"baseUrl": base_url, "sets": sets, "fixtures": {r["code"]: r for r in results},
                "sellers": {role: FIXTURE_SELLERS[role]["email"] for role in FIXTURE_SELLERS},
                "scopes": {"city": "bengaluru", "locality": "bengaluru-koramangala"}}
    if "placement" in sets:
        manifest["emptyRegistryCity"] = empty_registry_city(clients["owner"])
    gone = manifest["fixtures"].get("S10", {}).get("ref")
    if gone:
        manifest["goneRef"] = gone
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    failed = [r["code"] for r in results if "error" in r]
    log(f"  {len(results) - len(failed)}/{len(results)} fixtures ready in {time.monotonic() - started:.0f} s; "
        f"manifest {out}")
    if failed:
        raise RuntimeError(f"Fixtures failed: {', '.join(failed)}")
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description="Seed a running Nivas instance with demo data.")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL)
    parser.add_argument("--listings", type=int, default=36, help="how many listings to create")
    parser.add_argument("--skip-wait", action="store_true", help="do not wait for the API or the index")
    parser.add_argument("--webhook-secret", default=WEBHOOK_SECRET,
                        help="the payment webhook secret the backend is configured with")
    parser.add_argument("--allow-remote", action="store_true",
                        help="allow a non-local --base-url (staging, the shared demo stack); never production")
    parser.add_argument("--seo-fixtures", action="store_true", help="also create the fixed SEO listing set")
    parser.add_argument("--placement-fixtures", action="store_true",
                        help="also create the placement UAT fixtures (P1-P3, V1-V6, C1-C5, A1, X1-X2)")
    parser.add_argument("--fixtures-only", action="store_true", help="create only the requested fixtures")
    parser.add_argument("--repair-pincodes", action="store_true",
                        help="only give live catalogue listings their city's pincode, in place (PM-SEEKER-04)")
    parser.add_argument("--fixtures-out", type=Path, default=testdata.run_dir() / "fixtures.json",
                        help="where to write the fixture ids and refs (default $NIVAS_RUN_DIR/fixtures.json)")
    parser.add_argument("--sms-stub", default=os.environ.get("NIVAS_SMS_STUB_URL"),
                        help="SMS stub the stack sends through (scripts/stubs, e.g. http://127.0.0.1:9119): verify the "
                             "demo accounts' phones, which DEC-64 needs before a seller's number is revealed")
    parser.add_argument("--lifecycle-jobs", action="store_true",
                        help="finally run the ADMIN non-production job triggers (needs NIVAS_CONTRACT_ADMIN_EMAIL "
                             "and NIVAS_CONTRACT_ADMIN_PASSWORD)")
    args = parser.parse_args()
    # Before any request: demo data never goes to production, and a shared stack needs an explicit flag.
    testdata.refuse_unsafe_target(args.base_url, args.allow_remote, "seed-demo.py")
    sets = [name for name, wanted in (("seo", args.seo_fixtures), ("placement", args.placement_fixtures)) if wanted]
    if args.fixtures_only and not sets and not args.lifecycle_jobs:
        parser.error("--fixtures-only needs --seo-fixtures, --placement-fixtures and/or --lifecycle-jobs")
    admin = (os.environ.get("NIVAS_CONTRACT_ADMIN_EMAIL"), os.environ.get("NIVAS_CONTRACT_ADMIN_PASSWORD"))
    if args.lifecycle_jobs and not all(admin):
        parser.error("--lifecycle-jobs needs NIVAS_CONTRACT_ADMIN_EMAIL and NIVAS_CONTRACT_ADMIN_PASSWORD")

    owner_client = Client(args.base_url)
    if args.repair_pincodes:
        if not args.skip_wait:
            wait_for_api(owner_client)
        return 1 if repair_pincodes(args.base_url) else 0
    if args.fixtures_only:
        if not args.skip_wait:
            wait_for_api(owner_client)
        if sets:
            seed_fixtures(args.base_url, args.webhook_secret, sets, args.fixtures_out)
        if args.lifecycle_jobs:
            run_lifecycle_jobs(args.base_url, *admin)
        return 0

    if not args.skip_wait:
        wait_for_api(owner_client)

    log("\nAccounts")
    owner = sign_in(owner_client, OWNER)

    agent_client = Client(args.base_url)
    sign_in(agent_client, AGENT)

    seeker_client = Client(args.base_url)
    seeker = sign_in(seeker_client, SEEKER)

    log("\nPhones (DEC-64: reveal shows only OTP-verified seller phones)")
    if args.sms_stub:
        for client, account in ((owner_client, OWNER), (agent_client, AGENT), (seeker_client, SEEKER)):
            verify_phone(client, account, args.sms_stub)
    else:
        log("  not verified: without --sms-stub a reveal on the demo listings answers 403 seller_enquiries_only")

    log("\nPlans")
    sellers = [owner_client, agent_client]
    for seller in sellers:
        ensure_plan(seller, args.webhook_secret)

    log("\nLocalities")
    by_city = load_localities(owner_client)
    flat_localities = [locality for localities in by_city.values() for locality in localities]
    log(f"  {len(flat_localities)} localities across {len(by_city)} cities")

    log(f"\nCreating {args.listings} listings")
    created: list[dict] = []
    published_by: dict[int, int] = {}
    for index in range(args.listings):
        locality = flat_localities[index % len(flat_localities)]
        # The owner takes the first PLAN_SIZE, the agent the rest.
        seller_index = 0 if index < PLAN_SIZE else 1
        seller = sellers[seller_index]
        try:
            listing = seller.post("/api/v1/properties", build_listing(locality, index))
            # The first publish after a purchase may beat the plan's event.
            patience = 30 if seller_index not in published_by else 0
            publish(seller, listing["id"], patience)
            published_by[seller_index] = published_by.get(seller_index, 0) + 1
            created.append(listing)
            if (index + 1) % 6 == 0:
                log(f"  published {index + 1}/{args.listings}")
        except ApiError as error:
            log(f"  FAILED on listing {index + 1}: {error}")

    log(f"  {len(created)} published.")

    if not args.skip_wait and created:
        wait_for_index(owner_client, len(created))

    # A handful of enquiries, so the owner's inbox is not empty. The endpoint
    # allows five per hour per caller, so this stays under that deliberately.
    log("\nEnquiries")
    sent = 0
    for listing in created[:4]:
        try:
            seeker_client.post(
                f"/api/v1/properties/{listing['id']}/leads",
                {
                    "name": SEEKER["fullName"],
                    "email": SEEKER["email"],
                    "phone": SEEKER["phone"],
                    "message": "Is this still available? I'd like to visit this weekend.",
                    "source": "WEB",
                },
                headers={"Idempotency-Key": f"seed-{listing['id']}"},
            )
            sent += 1
        except ApiError as error:
            if error.status == 429:
                log("  hit the hourly enquiry limit, which is the limiter working.")
                break
            log(f"  FAILED: {error}")
    log(f"  {sent} enquiries sent.")

    log("\nSaved searches")
    saved_searches = [
        {
            "name": "2 BHK in Bengaluru under 45k",
            "criteria": {
                "city": "Bengaluru",
                "listingType": "RENT",
                "bedrooms": [2],
                "maxPrice": 45000,
            },
            "alertFrequency": "DAILY",
        },
        {
            "name": "Verified villas to buy",
            "criteria": {"listingType": "SALE", "propertyTypes": ["VILLA"], "verifiedOnly": True},
            "alertFrequency": "WEEKLY",
        },
        {
            "name": "Anything with a gym and parking",
            "criteria": {"amenities": ["GYM", "PARKING"]},
            "alertFrequency": "NONE",
        },
    ]
    for saved in saved_searches:
        try:
            seeker_client.post("/api/v1/saved-searches", saved)
            log(f"  {saved['name']}")
        except ApiError as error:
            if error.status == 409:
                log(f"  {saved['name']} (already existed)")
            else:
                log(f"  FAILED: {error}")

    if sets:
        seed_fixtures(args.base_url, args.webhook_secret, sets, args.fixtures_out)
    if args.lifecycle_jobs:
        run_lifecycle_jobs(args.base_url, *admin)

    log("\n" + "=" * 62)
    log("Done. Sign in at http://localhost:3000/login")
    log("")
    log(f"  Owner   {OWNER['email']} / {OWNER['password']}")
    log(f"          {owner['role']} — has listings and enquiries")
    log(f"  Agent   {AGENT['email']} / {AGENT['password']}")
    log(f"          {AGENT['role']} — has the rest of the listings")
    log(f"  Seeker  {SEEKER['email']} / {SEEKER['password']}")
    log(f"          {seeker['role']} — has saved searches")
    log("")
    log("Try:")
    log("  http://localhost:3000/search?q=koramangala&bedrooms=2&listingType=RENT")
    log("  http://localhost:3000/search?lat=12.9352&lon=77.6245&radiusKm=5&sort=DISTANCE")
    log("=" * 62)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
    except RuntimeError as error:
        print(f"\n{error}", file=sys.stderr)
        sys.exit(1)
