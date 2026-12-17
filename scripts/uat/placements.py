#!/usr/bin/env python3
"""Placement API UAT (QA1-J): the paid-placement rows of the round-2 UAT plan, driven through the API.

    python3 scripts/seed-demo.py --fixtures-only --placement-fixtures        # once per stack
    python3 scripts/uat/placements.py                                         # localhost:8080
    python3 scripts/uat/placements.py --base-url https://uat.example --allow-remote --junit placements.xml
    python3 scripts/uat/placements.py --read-only                             # gate and serve shape, no purchases
    python3 scripts/uat/placements.py --list

Uses the seed-demo.py fixtures (P1-P3, V1-V6, A1, X1-X2; manifest from --fixtures, default
$NIVAS_RUN_DIR/fixtures.json). Paths are the ones DEC-12 fixed: serve `GET /search/promoted`, counting
`POST /analytics/promotion-events`, checkout `POST /checkout`. Every failure names its UAT row and PL rule.

A full run buys placements through the configured gateway (signed mock webhook with NIVAS_WEBHOOK_SECRET or the
dev default; or the Razorpay stub at --razorpay-stub), creates a few `UAT qa1-<run> …` listings under the
fixture owner and one tagged seeker `e2e+qa1uat-<run>-seeker@nivas.test`, then tears it all down in UAT-238:
ADMIN cancels every placement it bought, the run's listings are archived, and free slots must equal the
snapshot taken before the first purchase. Accounts and orders that the API cannot delete yet go to the
leftover manifest for cleanup-test-data.py.

Credentials: fixture sellers use the dev password on localhost, else NIVAS_UAT_FIXTURE_PASSWORD; ADMIN rows use
NIVAS_CONTRACT_ADMIN_EMAIL/_PASSWORD. Rows whose ticket has not reached the stack are listed in
scripts/uat/placements-pending.json and report PENDING. Exit codes as smoke-api.py: 0 ok, 1 a row failed
(--strict: also PENDING/FIXED/NOTRUN), 2 usage or connection error.
"""
from __future__ import annotations

import argparse
import os
import sys
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import uatlib  # noqa: E402
from uatlib import Asserter, LiveCheck, NotRun, Stop, UatCtx, dig, items_of  # noqa: E402

from nivas_contract import pii, runner, tokens  # noqa: E402

PENDING_FILE = Path(__file__).resolve().parent / "placements-pending.json"
DEFAULT_SURFACES_LIVE = "CITY_HOME_HERO,CITY_HOME_FEATURED,NATIONAL_HOME_HERO"
BOOST_SURFACES = {"BOOST_SEARCH": "SEARCH_TOP", "BOOST_LOCALITY": "LOCALITY_TOP", "SEARCH_SPOTLIGHT":
                  "SEARCH_SIDEBAR", "CONQUEST": "SIMILAR_RAIL", "ALERT_SPONSOR": "ALERT_EMAIL"}
ALWAYS_ON_SALE = ("BOOST_CITY_HOME", "AUDIENCE_MAXIMIZER")
CITY, LOCALITY = "bengaluru", "bengaluru-koramangala"
# UAT-143 (a): the page context P1 (owner, rent, 2 BHK, 40k, Koramangala) matches.
MATCHING = {"listingType": "RENT", "city": CITY, "bedrooms": 2, "maxPrice": 45000}
GOOGLEBOT = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
BROWSER = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
# The surface row that must pass before a package may stay on sale (UAT-141, PL-10).
SURFACE_ROWS = {"SEARCH_TOP": ["UAT-142", "UAT-143", "UAT-144"], "LOCALITY_TOP": ["UAT-156", "PL-6"],
                "SEARCH_SIDEBAR": ["UAT-157"], "SIMILAR_RAIL": ["UAT-159"],
                "ALERT_EMAIL": ["UAT-162 (vendors.py / qa2)"], "CITY_HOME_HERO": ["UAT-049 (qa2)"],
                "CITY_HOME_FEATURED": ["UAT-049 (qa2)"], "NATIONAL_HOME_HERO": ["UAT-055 (qa2)"]}

CHECKS: list[LiveCheck] = []


def check(row: str, title: str, writes: bool = False, run_last: bool = False):
    def register(fn):
        CHECKS.append(LiveCheck(f"uat.placements.{row}", f"{row} {title}", fn, section="placements",
                                writes=writes, run_last=run_last))
        return fn
    return register


# ------------------------------------------------------------------------------------------------ helpers

def serve(ctx: UatCtx, surfaces: str, **params):
    return ctx.get("/search/promoted", {"surfaces": surfaces, **params})


def served(r, part: str = "top") -> list[dict]:
    body = r.json if isinstance(r.json, dict) else {}
    return [i for i in body.get(part) or [] if isinstance(i, dict)]


def served_ids(r, part: str = "top") -> list[str]:
    return [str(dig(i, "listing", "id")) for i in served(r, part)]


def need_serve(r) -> None:
    if r.status == 404:
        raise Stop("GET /search/promoted is not on this stack (404)")
    if r.status != 200:
        raise Stop(f"GET /search/promoted: HTTP {r.status} {r.text[:200]}")


def packages(ctx: UatCtx, **query) -> list[dict]:
    r = ctx.get("/packages", query or None)
    if r.status != 200 or not isinstance(r.json, list):
        raise Stop(f"GET /packages: HTTP {r.status}")
    return [p for p in r.json if isinstance(p, dict)]


def listed(ctx: UatCtx) -> set[str]:
    if "listed" not in ctx._cache:
        ctx._cache["listed"] = {p.get("code") for p in packages(ctx)}
    return ctx._cache["listed"]


def need_listed(ctx: UatCtx, package: str) -> None:
    if package not in listed(ctx):
        raise NotRun(f"{package} is not on sale here ({BOOST_SURFACES.get(package)} not in "
                     f"NIVAS_PLACEMENT_SURFACES_LIVE); its rows run on the UAT stack with every surface live")


def free_slots(ctx: UatCtx) -> dict:
    """{(package, scope): freeSlots} for every boost package and scope the run touches."""
    out = {}
    for scope in (CITY, LOCALITY, ""):
        try:
            rows = packages(ctx, scope=scope) if scope else packages(ctx)
        except Stop:
            continue
        for p in rows:
            for surface, free in scope_free(p, scope).items():
                out[f"{p.get('code')}|{surface}|{scope or None}"] = free
    return out


def scope_free(package: dict, scope: str) -> dict:
    """{surface: free slots} for a /packages row: `freeSlots` (§3.14 as amended by DEC-108 d; in the ?scope= scope,
    or the unscoped surfaces without one), or the `preview` a ?listingId= read adds."""
    out = {v.get("surface"): v["freeSlots"] for v in package.get("preview") or []
           if isinstance(v, dict) and "freeSlots" in v and v.get("scopeKey") in (scope, None, "")}
    if not out and isinstance(package.get("freeSlots"), dict):
        out = dict(package["freeSlots"])
    return out


def order_id_of(order: dict):
    """POST /checkout answers `orderId`; GET /orders/{id} answers `id` (BillingDtos.OrderResponse)."""
    return order.get("orderId") or order.get("id")


def placement(ctx: UatCtx, package: str, listing_code_or_id: str, auth: str = "fixture-owner") -> dict:
    """The run's paid placement of `package` for a listing: bought once per run, reused by later rows."""
    listing_id = ctx.fx(listing_code_or_id)["id"] if len(listing_code_or_id) <= 4 else listing_code_or_id
    key = f"placement:{package}:{listing_id}"
    if key in ctx._cache:
        return ctx._cache[key]
    need_listed(ctx, package)
    try:
        order = ctx.pay(Asserter(), auth, package, listing_id)
    except Stop as e:
        if "sold_out" in str(e):
            raise Stop(f"{package} is sold out for this scope before the run used it: another run's placements are "
                       f"still live (admin-cancel them, UAT-238) — {e}") from None
        raise
    rows = [p for p in order.get("placements") or [] if isinstance(p, dict)]
    if not rows:
        raise Stop(f"order {order_id_of(order)} for {package} is PAID but lists no placements (BE2-18)")
    found = {"order": order, "placements": rows, "listingId": listing_id, "auth": auth}
    ctx.made.setdefault("placements", []).extend(p.get("placementId") for p in rows)
    ctx._cache[key] = found
    return found


def run_listing(ctx: UatCtx, label: str, publish: bool = True, price: int = 32000) -> str:
    """A run-scoped listing under the fixture owner, titled `UAT qa1-<run> …` (archived in UAT-238).

    Prices stay under MATCHING's maxPrice, so the boost is served on the rows' searches, and more than 5 % from
    P1-P3 (36,000 / 40,000 / 44,000) and from each other, or the same-home check (DEC-99 c) refuses the
    publish as duplicate_own_listing. Returns once monetization's listing replica knows the listing."""
    key = f"run-listing:{label}"
    if key in ctx._cache:
        return ctx._cache[key]
    p1 = ctx.get(f"/properties/{ctx.fx('P1')['id']}/manage", auth="fixture-owner")
    if p1.status != 200 or not isinstance(p1.json, dict):
        raise Stop(f"cannot read P1 to copy its address: HTTP {p1.status}")
    src = p1.json
    body = {k: src.get(k) for k in ("description", "listingType", "propertyType", "bedrooms", "bathrooms",
                                    "balconies", "furnishing", "carpetAreaSqft", "builtUpAreaSqft", "addressLine",
                                    "city", "state", "pincode", "latitude", "longitude", "amenities")}
    body.update(title=f"UAT qa1-{ctx.run_id} {label} 2 BHK in Koramangala", price=price, priceNegotiable=False,
                localityId=dig(src, "locality", "id"), images=[{"url": i.get("url")} for i in src.get("images") or []])
    r = ctx.request("POST", "/properties", auth="fixture-owner", body=body)
    if r.status != 201:
        raise Stop(f"could not create the run listing {label}: HTTP {r.status} {r.text[:200]}")
    lid = r.json["id"]
    ctx.made.setdefault("listings", []).append(lid)
    if publish:
        ctx.request("PATCH", f"/properties/{lid}/status", auth="fixture-owner", body={"status": "PENDING_REVIEW"})
        deadline = time.monotonic() + 30
        while True:
            p = ctx.request("PATCH", f"/properties/{lid}/status", auth="fixture-owner", body={"status": "ACTIVE"})
            if p.status == 200 or time.monotonic() > deadline:
                break
            time.sleep(1)
        if p.status != 200:
            raise Stop(f"could not publish the run listing {label}: HTTP {p.status} {p.text[:200]}")
    await_replica(ctx, lid, active=publish)
    ctx._cache[key] = lid
    return lid


def await_replica(ctx: UatCtx, lid: str, active: bool, seconds: float = 30) -> None:
    """Checkout, move and the pricing page read monetization's listing replica, fed from nivas.listing.v1 a
    second or two after the listing changes; until then the listing reads as not_your_listing."""
    def known():
        r = ctx.get("/packages", {"listingId": lid}, auth="fixture-owner")
        rows = [x for x in (r.json if isinstance(r.json, list) else [])
                if isinstance(x, dict) and (x.get("slotsPerSurface") or x.get("surfaces"))]
        if not rows:
            return True  # nothing promotable on sale: nothing reads the replica
        reason = rows[0].get("ineligibleReason")
        return reason != "not_your_listing" and (not active or reason != "listing_not_active")
    if not eventually(known, seconds=seconds, every=1):
        raise Stop(f"monetization's listing replica did not pick up run listing {lid} within {seconds:.0f} s")


def eventually(probe, seconds: float = 65, every: float = 2):
    """Serving caches the placement list for 30 s and the response for 60 s at the edge: poll up to 65 s."""
    deadline = time.monotonic() + seconds
    while True:
        value = probe()
        if value or time.monotonic() >= deadline:
            return value
        time.sleep(every)


def delivery(ctx: UatCtx, order_id: str, auth: str = "fixture-owner", placement_id: str | None = None) -> dict:
    r = ctx.get(f"/orders/{order_id}/delivery", auth=auth)
    if r.status != 200 or not isinstance(r.json, dict):
        raise Stop(f"GET /orders/{order_id}/delivery: HTTP {r.status} {r.text[:200]}")
    rows = [p for p in r.json.get("placements") or [] if isinstance(p, dict)]
    if placement_id:
        rows = [p for p in rows if p.get("placementId") == placement_id]
    if not rows:
        raise Stop(f"the delivery report of order {order_id} has no placement {placement_id or ''}")
    return rows[0]


def post_events(ctx: UatCtx, events: list[dict], page_view: str | None = None, user_agent: str = BROWSER,
                auth: str | None = None):
    return ctx.request("POST", "/analytics/promotion-events", auth=auth, headers={"User-Agent": user_agent},
                       body={"pageViewId": page_view or str(uuid.uuid4()), "events": events})


def matches_context(ctx: UatCtx, listing_id: str, params: dict) -> bool:
    """Whether a served listing satisfies the page's filters (read from its public detail)."""
    d = ctx.get(f"/properties/{listing_id}")
    if d.status != 200 or not isinstance(d.json, dict):
        return False
    x = d.json
    city = str(x.get("citySlug") or x.get("city") or "").lower()
    rules = [
        str(x.get("listingType")) == params.get("listingType", x.get("listingType")),
        city == str(params.get("city", city)).lower(),
        "bedrooms" not in params or x.get("bedrooms") == params["bedrooms"],
        "maxPrice" not in params or float(x.get("price") or 0) <= params["maxPrice"],
        "furnishing" not in params or x.get("furnishing") == params["furnishing"],
        "sellerType" not in params or (x.get("sellerType") or dig(x, "owner", "type")) == params["sellerType"],
        "localitySlugs" not in params or (x.get("localitySlug") or dig(x, "locality", "slug")) in
        {f"{city}-{s}" if not s.startswith(city) else s for s in str(params["localitySlugs"]).split(",")}
        | set(str(params["localitySlugs"]).split(",")),
    ]
    return all(rules)


def search_top_token(ctx: UatCtx, listing_id: str) -> tuple[str, str]:
    r = serve(ctx, "SEARCH_TOP", **MATCHING)
    need_serve(r)
    for item in served(r):
        if str(dig(item, "listing", "id")) == listing_id and item.get("impressionToken"):
            return item["impressionToken"], item.get("placementId")
    raise Stop(f"P1 was not served on SEARCH_TOP with an impressionToken (UAT-142 first)")


# --------------------------------------------------------------------------------------------------- rows

@check("snapshot", "free slots before the run (for UAT-238)")
def _(ctx, a):
    ctx.made["slots-before"] = free_slots(ctx)
    a.note(f"{len(ctx.made['slots-before'])} (package, surface, scope) slot counters recorded")


@check("UAT-139", "delivery gate: packages on sale follow NIVAS_PLACEMENT_SURFACES_LIVE (PL-10)")
def _(ctx, a):
    live = set(filter(None, ctx.surfaces_live.split(",")))
    on_sale = listed(ctx)
    for package in ALWAYS_ON_SALE:
        a.that(package in on_sale, f"{package} should stay on sale (PL-10, DEC-12)")
    for package, surface in BOOST_SURFACES.items():
        wanted = surface in live and (surface != "ALERT_EMAIL" or ctx.email_enabled)
        a.that((package in on_sale) == wanted,
               f"{package} is {'listed' if package in on_sale else 'not listed'} but {surface} is "
               f"{'live' if wanted else 'not live'} (PL-10)")
        if package not in on_sale and ctx.write:
            r = ctx.request("POST", "/checkout", auth="fixture-owner",
                            body={"packageCode": package, "listingId": ctx.fx("P1")["id"],
                                  "propertyId": ctx.fx("P1")["id"]})
            a.that(r.status == 409 and dig(r.json, "code") == "package_unavailable",
                   f"checkout of gated {package}: expected 409 package_unavailable, got {r.status} {r.text[:120]}")
            if r.status == 201:  # a gated package sold: record the order so cleanup can find it
                ctx.made.setdefault("orders", []).append(dig(r.json, "orderId"))


@check("UAT-142", "serve: P1 served while ACTIVE; public cache; no personal data (PL-1)", writes=True)
def _(ctx, a):
    p1 = ctx.fx("P1")["id"]
    for package in ("BOOST_SEARCH",):
        placement(ctx, package, "P1")
    r = eventually(lambda: (lambda x: x if p1 in served_ids(x) else None)(serve(ctx, "SEARCH_TOP", **MATCHING)))
    r = r or serve(ctx, "SEARCH_TOP", **MATCHING)
    need_serve(r)
    a.that(p1 in served_ids(r), "P1 holds BOOST_SEARCH and is ACTIVE but was not served on a matching "
                                "SEARCH_TOP request within 65 s (UAT-142, PL-1)")
    a.cache(r, "public, max-age=60")
    a.no_pii(r, "promoted serve")
    for item in served(r) + served(r, "sidebar"):
        lid = dig(item, "listing", "id")
        d = ctx.get(f"/properties/{lid}")
        a.that(d.status == 200 and dig(d.json, "status") in (None, "ACTIVE"),
               f"served listing {lid} is not ACTIVE (HTTP {d.status}, {dig(d.json, 'status')}) (PL-1)")
        a.that(bool(item.get("impressionToken")) and bool(item.get("creativeSlot")),
               f"served item for {lid} lacks impressionToken/creativeSlot (§3.10)")


@check("UAT-143", "serve: only page contexts P1 matches return it; no stand-in (PL-2, PL-3)", writes=True)
def _(ctx, a):
    p1 = ctx.fx("P1")["id"]
    placement(ctx, "BOOST_SEARCH", "P1")
    r = serve(ctx, "SEARCH_TOP", **MATCHING)
    need_serve(r)
    a.that(p1 in served_ids(r), "(a) rent/bengaluru/2 BHK/≤45k should return P1 (PL-2)")
    contexts = {
        "(b) buy": dict(MATCHING, listingType="SALE"),
        "(c) pune": dict(MATCHING, city="pune"),
        "(d) 3 BHK": dict(MATCHING, bedrooms=3),
        "(e) max 30k": dict(MATCHING, maxPrice=30000),
        "(f) agent only": dict(MATCHING, sellerType="AGENT"),
        "(g) furnished": dict(MATCHING, furnishing="FULLY_FURNISHED"),
        "(h) indiranagar": dict(MATCHING, localitySlugs="bengaluru-indiranagar"),
    }
    for label, params in contexts.items():
        x = serve(ctx, "SEARCH_TOP", **params)
        need_serve(x)
        ids = served_ids(x)
        a.that(p1 not in ids, f"{label}: P1 served on a page it does not match (PL-2)")
        stray = [i for i in ids if not matches_context(ctx, i, params)]
        a.that(not stray, f"{label}: served {stray}, which do not match the page's filters (PL-3: no stand-in)")


@check("UAT-144", "rotation: 30 calls give ≥ 2 orders and each of P1–P3 first at least once (PL-7)", writes=True)
def _(ctx, a):
    ids = [ctx.fx(c)["id"] for c in ("P1", "P2", "P3")]
    for code in ("P1", "P2", "P3"):
        placement(ctx, "BOOST_SEARCH", code)
    eventually(lambda: set(ids) <= set(served_ids(serve(ctx, "SEARCH_TOP", **MATCHING))))
    orders, firsts = set(), set()
    for _ in range(30):
        r = serve(ctx, "SEARCH_TOP", **MATCHING)
        need_serve(r)
        top = [i for i in served_ids(r) if i in ids]
        orders.add(tuple(top))
        if top:
            firsts.add(top[0])
    a.that(len(orders) >= 2, f"only {len(orders)} distinct order(s) of P1–P3 in 30 calls (PL-7)")
    a.that(firsts == set(ids), f"first position over 30 calls: {sorted(firsts)}; expected each of P1–P3 (PL-7)")


@check("PL-6", "fill: LOCALITY_TOP first, ≤ 3 on top, no duplicates; sidebar never repeats (UAT-147/155 API)",
       writes=True)
def _(ctx, a):
    need_listed(ctx, "BOOST_LOCALITY")
    placement(ctx, "BOOST_LOCALITY", "P1")
    for code in ("P2", "P3"):
        placement(ctx, "BOOST_SEARCH", code)
    params = dict(MATCHING, localitySlugs=LOCALITY)
    r = eventually(lambda: (lambda x: x if ctx.fx("P1")["id"] in served_ids(x) else None)(
        serve(ctx, "LOCALITY_TOP,SEARCH_TOP,SEARCH_SIDEBAR", **params)))
    r = r or serve(ctx, "LOCALITY_TOP,SEARCH_TOP,SEARCH_SIDEBAR", **params)
    need_serve(r)
    top = served(r)
    surfaces = [i.get("surface") for i in top]
    a.that(len(top) <= 3, f"{len(top)} cards on top (max 3, PL-6)")
    a.that(len(set(served_ids(r))) == len(top), "a listing appears twice on top (PL-6)")
    a.that(surfaces == sorted(surfaces, key=lambda s: s != "LOCALITY_TOP"),
           f"LOCALITY_TOP must fill first: {surfaces} (PL-6)")
    a.that(not set(served_ids(r, "sidebar")) & set(served_ids(r)), "the sidebar repeats a top listing (PL-6)")
    two = serve(ctx, "LOCALITY_TOP,SEARCH_TOP", **dict(MATCHING, localitySlugs=f"{LOCALITY},bengaluru-hsr-layout"))
    a.that(not [i for i in served(two) if i.get("surface") == "LOCALITY_TOP"],
           "a two-locality query served LOCALITY_TOP (§3.10: exactly one locality)")


@check("UAT-156", "locality boost: scope from the listing, per-locality slots, sold out at capacity", writes=True)
def _(ctx, a):
    need_listed(ctx, "BOOST_LOCALITY")
    bought = placement(ctx, "BOOST_LOCALITY", "P1")
    scopes = {p.get("scopeKey") for p in bought["placements"]}
    a.that(scopes == {LOCALITY}, f"P1's BOOST_LOCALITY booked scope {scopes}, expected {{'{LOCALITY}'}} (BE2-14)")
    rows = [p for p in packages(ctx, scope=LOCALITY) if p.get("code") == "BOOST_LOCALITY"]
    free_by_surface = scope_free(rows[0], LOCALITY) if rows else {}
    a.that("LOCALITY_TOP" in free_by_surface,
           f"GET /packages?scope={LOCALITY} gives no LOCALITY_TOP free-slot count for BOOST_LOCALITY")
    free = free_by_surface.get("LOCALITY_TOP", 0)
    for code in ("P2", "P3", "C1"):
        if free <= 0:
            break
        placement(ctx, "BOOST_LOCALITY", code)
        free -= 1
    r = ctx.request("POST", "/checkout", auth="fixture-owner",
                    body={"packageCode": "BOOST_LOCALITY", "listingId": ctx.fx("C2")["id"],
                          "propertyId": ctx.fx("C2")["id"]})
    a.that(r.status == 409 and dig(r.json, "code") == "sold_out",
           f"a purchase past capacity in {LOCALITY}: expected 409 sold_out, got {r.status} {r.text[:120]}")
    if r.status == 201:
        ctx.made.setdefault("orders", []).append(dig(r.json, "orderId"))


@check("UAT-157", "spotlight (API): P1 in the sidebar on matching searches only (F-04, PL-2)", writes=True)
def _(ctx, a):
    p1 = ctx.fx("P1")["id"]
    placement(ctx, "SEARCH_SPOTLIGHT", "P1")
    r = eventually(lambda: (lambda x: x if p1 in served_ids(x, "sidebar") else None)(
        serve(ctx, "SEARCH_SIDEBAR", **MATCHING)))
    a.that(r is not None, "P1 not in the sidebar of a matching search within 65 s")
    for label, params in {"buy": dict(MATCHING, listingType="SALE"), "pune": dict(MATCHING, city="pune")}.items():
        a.that(p1 not in served_ids(serve(ctx, "SEARCH_SIDEBAR", **params), "sidebar"),
               f"P1 in the sidebar of a {label} search (PL-2)")


@check("UAT-159", "conquest (API): P1 on V1's rail only; never on V2–V6 (F-06)", writes=True)
def _(ctx, a):
    p1 = ctx.fx("P1")["id"]
    placement(ctx, "CONQUEST", "P1")
    r = eventually(lambda: (lambda x: x if p1 in served_ids(x, "rail") else None)(
        serve(ctx, "SIMILAR_RAIL", forListing=ctx.fx("V1")["id"])))
    a.that(r is not None, "P1 not on V1's rail within 65 s (F-06)")
    reasons = {"V2": "price outside ±25 %", "V3": "bedrooms beyond ±1", "V4": "sale page", "V5": "Pune",
               "V6": "P1's own seller"}
    for code, why in reasons.items():
        x = serve(ctx, "SIMILAR_RAIL", forListing=ctx.fx(code)["id"])
        need_serve(x)
        a.that(p1 not in served_ids(x, "rail"), f"P1 on {code}'s rail ({why}) (F-06)")
    bad = serve(ctx, "SIMILAR_RAIL,SEARCH_TOP", forListing=ctx.fx("V1")["id"])
    a.problem(bad, 400, "invalid_parameter")


@check("UAT-149", "server counting: valid, replayed, forged, expired, bot, self-view, click (PL-9)", writes=True)
def _(ctx, a):
    bought = placement(ctx, "BOOST_SEARCH", "P1")
    token, placement_id = search_top_token(ctx, ctx.fx("P1")["id"])
    order_id = order_id_of(bought["order"])
    before = delivery(ctx, order_id, placement_id=placement_id)
    pv = str(uuid.uuid4())
    r = post_events(ctx, [{"token": token, "type": "IMPRESSION"}], pv)
    a.status(r, 202)
    a.that(not r.headers.get("Set-Cookie"), "the counting intake set a cookie (PL-9)")
    a.status(post_events(ctx, [{"token": token, "type": "IMPRESSION"}], pv), 202)            # (b) replay
    forged = token[:-2] + ("AA" if not token.endswith("AA") else "BB")
    a.problem(post_events(ctx, [{"token": forged, "type": "IMPRESSION"}]), 400, "invalid_token")   # (c)
    claims = tokens.decode(token) or {}
    expired = tokens.sign("promo", {k: v for k, v in claims.items() if k not in ("u", "iat", "exp")},
                          ttl_seconds=60, iat=int(time.time()) - 3600)
    if tokens.verify("promo", token) is None:
        a.note("(d) skipped: this stack's promo secret is not the one in NIVAS_PROMOTION_TOKEN_SECRET")
    else:
        a.problem(post_events(ctx, [{"token": expired, "type": "IMPRESSION"}]), 400, "invalid_token")
    a.status(post_events(ctx, [{"token": token, "type": "IMPRESSION"}], user_agent=GOOGLEBOT), 202)   # (e)
    a.status(post_events(ctx, [{"token": token, "type": "IMPRESSION"}], auth="fixture-owner"), 202)   # (f)
    a.status(post_events(ctx, [{"token": token, "type": "CLICK"}]), 202)                              # (g)
    after = eventually(lambda: (lambda d: d if d.get("clicks", 0) > before.get("clicks", 0) else None)(
        delivery(ctx, order_id, placement_id=placement_id)), seconds=20) or delivery(ctx, order_id,
                                                                                     placement_id=placement_id)
    a.that(after.get("impressions", 0) - before.get("impressions", 0) == 1,
           f"impressions went {before.get('impressions')} → {after.get('impressions')}; expected +1: one valid, "
           f"the replay, forged, expired, bot and self-view not counted (PL-9)")
    a.that(after.get("clicks", 0) - before.get("clicks", 0) == 1,
           f"clicks went {before.get('clicks')} → {after.get('clicks')}; expected +1 (PL-9)")


@check("UAT-166", "delivery figures right after posting: 5 impressions, 2 clicks, 1 lead (F-08, T-07)",
       writes=True)
def _(ctx, a):
    bought = placement(ctx, "BOOST_SEARCH", "P1")
    p1 = ctx.fx("P1")["id"]
    token, placement_id = search_top_token(ctx, p1)
    order_id = order_id_of(bought["order"])
    before = delivery(ctx, order_id, placement_id=placement_id)
    views = [str(uuid.uuid4()) for _ in range(5)]
    for pv in views:
        a.status(post_events(ctx, [{"token": token, "type": "IMPRESSION"}], pv), 202)
    for pv in views[:3]:
        post_events(ctx, [{"token": token, "type": "IMPRESSION"}], pv)
    for _ in range(2):
        post_events(ctx, [{"token": token, "type": "IMPRESSION"}], user_agent=GOOGLEBOT)
    for pv in views[:2]:
        a.status(post_events(ctx, [{"token": token, "type": "CLICK"}], pv), 202)
    seeker = ctx.register_tagged("seeker")
    lead = ctx.request("POST", f"/properties/{p1}/leads", auth=seeker, body={
        "name": "UAT qa1 seeker", "email": f"e2e+qa1uat-{ctx.run_id}-attr@nivas.test",  # required (LeadDtos)
        "phone": uatlib.FAKE_PHONE, "promotionToken": token,
        "message": f"UAT qa1-{ctx.run_id} attribution check"})
    a.that(lead.status in (200, 201, 202), f"enquiry with promotionToken: HTTP {lead.status} {lead.text[:150]}")
    after = eventually(lambda: (lambda d: d if d.get("leads", 0) > before.get("leads", 0) else None)(
        delivery(ctx, order_id, placement_id=placement_id)), seconds=20) or delivery(
        ctx, order_id, placement_id=placement_id)
    deltas = {k: after.get(k, 0) - before.get(k, 0) for k in ("impressions", "clicks", "leads")}
    a.that(deltas == {"impressions": 5, "clicks": 2, "leads": 1},
           f"report moved by {deltas}; expected 5 impressions, 2 clicks, 1 lead right after posting (F-08, T-07)")
    if after.get("impressions"):
        ctr = after.get("ctr")
        expected = after["clicks"] / after["impressions"]
        a.that(ctr is not None and (abs(float(ctr) - expected) < 0.01 or abs(float(ctr) - expected * 100) < 1),
               f"ctr {ctr} does not equal clicks/impressions {expected:.3f} (as a fraction or a percentage)")
    days = after.get("days") or []
    a.that(sum(d.get("impressions", 0) for d in days) == after.get("impressions"),
           "the daily rows do not add up to the total impressions (F-08)")


@check("UAT-167", "delivery report: buyer and ADMIN 200, another seller 404; CSV columns (F-08)", writes=True)
def _(ctx, a):
    order_id = order_id_of(placement(ctx, "BOOST_SEARCH", "P1")["order"])
    a.status(ctx.get(f"/orders/{order_id}/delivery", auth="fixture-owner"), 200)
    a.status(ctx.get(f"/orders/{order_id}/delivery", auth="fixture-agent"), 404)
    csv = ctx.get(f"/orders/{order_id}/delivery.csv", auth="fixture-owner")
    a.status(csv, 200)
    lines = csv.text.strip().splitlines()
    a.that(bool(lines) and lines[0].strip() == "date,surface,scope,impressions,clicks,leads",
           f"CSV header {lines[:1]}; expected date,surface,scope,impressions,clicks,leads")
    a.that(not pii.pii_findings(csv.text), "the CSV carries a phone number or an email address")
    try:
        a.status(ctx.get(f"/orders/{order_id}/delivery", auth="admin"), 200)
    except NotRun as e:
        a.note(f"ADMIN part not run: {e}")


@check("UAT-168", "ineligible days are marked with the reason (F-08)")
def _(ctx, a):
    raise NotRun("needs a closed-for-one-day fixture; T-27 has no listing-status backdating trigger, so this row "
                 "stays manual (qa1 fixture) until one exists")


@check("UAT-169", "eligibility: a DRAFT listing cannot be boosted; preview text (F-09)", writes=True)
def _(ctx, a):
    need_listed(ctx, "BOOST_SEARCH")
    draft = run_listing(ctx, "draft", publish=False)
    r = ctx.request("POST", "/checkout", auth="fixture-owner",
                    body={"packageCode": "BOOST_SEARCH", "listingId": draft, "propertyId": draft})
    a.problem(r, 400, "listing_not_eligible")
    if r.status == 201:
        ctx.made.setdefault("orders", []).append(dig(r.json, "orderId"))
    p = ctx.get("/packages", {"listingId": draft}, auth="fixture-owner")
    rows = [x for x in (p.json if isinstance(p.json, list) else []) if x.get("code") == "BOOST_SEARCH"]
    a.that(bool(rows) and rows[0].get("eligible") is False and rows[0].get("ineligibleReason") == "listing_not_active",
           f"GET /packages?listingId=<draft> BOOST_SEARCH: {rows[:1]}; expected eligible=false, listing_not_active")
    live = ctx.get("/packages", {"listingId": ctx.fx("P2")["id"]}, auth="fixture-owner")
    texts = [v.get("text") or "" for x in (live.json if isinstance(live.json, list) else [])
             if x.get("code") == "BOOST_SEARCH" for v in x.get("preview") or []]
    a.that(any("2 BHK in Koramangala" in t and "Bengaluru" in t for t in texts),
           f"preview text {texts[:1]} should name the listing's BHK, locality and city (F-09)")


@check("UAT-170", "move a boost: same end date, served within 60 s; other city 409; not owned refused (F-09)",
       writes=True)
def _(ctx, a):
    target = run_listing(ctx, "move-to", price=28000)
    bought = placement(ctx, "BOOST_SEARCH", "P3")
    source = ctx.fx("P3")["id"]
    pid = bought["placements"][0].get("placementId")
    ends = bought["placements"][0].get("endsOn")
    r = ctx.request("POST", f"/placements/{pid}/move", auth="fixture-owner", body={"targetListingId": target})
    a.status(r, 200)
    if r.status == 200:
        ctx.made["moved-to"] = target
        ctx._cache[f"placement:BOOST_SEARCH:{target}"] = dict(bought, listingId=target)
        # The move ends the old row (MOVED) and continues the slot as a new placement (BE2-20); the refusals
        # below are asked of the running one, or they all read placement_not_active.
        a.that(dig(r.json, "movedFrom") == pid, f"the moved placement's movedFrom is {dig(r.json, 'movedFrom')}, "
                                                f"expected {pid}")
        pid = dig(r.json, "placementId") or pid
    a.that(dig(r.json, "endsOn") == ends, f"endsOn changed on move: {ends} → {dig(r.json, 'endsOn')} (F-09)")
    moved = eventually(lambda: (lambda ids: target in ids and source not in ids)(
        served_ids(serve(ctx, "SEARCH_TOP", **MATCHING))))
    a.that(bool(moved), "after the move the target was not served (or P3 still was) within 65 s")
    pune = ctx.request("POST", f"/placements/{pid}/move", auth="fixture-owner",
                       body={"targetListingId": ctx.fx("X1")["id"]})
    a.problem(pune, 409, "scope_mismatch")
    other = ctx.request("POST", f"/placements/{pid}/move", auth="fixture-owner",
                        body={"targetListingId": ctx.fx("V1")["id"]})
    a.that(other.status in (403, 404), f"moving onto another seller's listing: HTTP {other.status}; expected 403/404")


@check("UAT-142.close", "serve: a closed listing leaves every surface within 60 s (PL-1)", writes=True)
def _(ctx, a):
    # Closes the run listing that received the moved boost in UAT-170, so the run never needs a fourth
    # SEARCH_TOP slot in Bengaluru (capacity 3: P1-P3 hold the others).
    u1 = ctx.made.get("moved-to")
    if not u1:
        u1 = run_listing(ctx, "close")
        placement(ctx, "BOOST_SEARCH", u1)
    seen = eventually(lambda: u1 in served_ids(serve(ctx, "SEARCH_TOP", **MATCHING)))
    if not seen:
        raise Stop("the boosted run listing never appeared on SEARCH_TOP (UAT-142)")
    r = ctx.request("DELETE", f"/properties/{u1}", auth="fixture-owner")
    a.status(r, 204)
    ctx.made["closed"] = u1
    started = time.monotonic()
    gone = eventually(lambda: u1 not in served_ids(serve(ctx, "SEARCH_TOP", **MATCHING))
                      and u1 not in served_ids(serve(ctx, "SEARCH_SIDEBAR", **MATCHING), "sidebar"))
    a.that(bool(gone), "the closed listing was still served after 65 s (UAT-142, PL-1)")
    a.note(f"gone after {time.monotonic() - started:.0f} s; under-review listings (UAT-212) are covered by QA1-L")


@check("UAT-171", "closing a boosted listing releases the placement with a credit note (F-09, BE2-04)",
       writes=True)
def _(ctx, a):
    closed = ctx.made.get("closed")
    if not closed:
        raise NotRun("needs UAT-142.close to have closed a boosted run listing")
    bought = ctx._cache.get(f"placement:BOOST_SEARCH:{closed}")
    order_id = order_id_of(bought["order"])
    order = eventually(lambda: (lambda o: o if any(p.get("status") == "RELEASED" for p in o.get("placements") or [])
                                else None)(ctx.get(f"/orders/{order_id}", auth="fixture-owner").json or {}),
                       seconds=20) or ctx.get(f"/orders/{order_id}", auth="fixture-owner").json or {}
    statuses = [p.get("status") for p in order.get("placements") or []]
    # UAT-170 moved this order's slot onto the closed listing: the row it left stays MOVED (BE2-20).
    running = [s for s in statuses if s != "MOVED"]
    a.that(running and all(s == "RELEASED" for s in running), f"placement statuses after close: {statuses}")
    a.that(bool(order.get("creditNotes")), "no credit note on the order after the release (BE2-04)")


@check("UAT-164", "alert sponsor negatives (F-07)")
def _(ctx, a):
    raise NotRun("drives saved-search alerts end to end (engagement → notification → Mailpit); automated with "
                 "the Mailpit reader in scripts/uat/vendors.py once BE3-11 lands")


@check("UAT-165", "alert sponsor: one national slot; a second seller is refused 409 (F-07)", writes=True)
def _(ctx, a):
    need_listed(ctx, "ALERT_SPONSOR")
    rows = [p for p in packages(ctx) if p.get("code") == "ALERT_SPONSOR"]
    # ALERT_EMAIL is national (unscoped): /packages without a scope carries its freeSlots (DEC-108 d).
    free = next((scope_free(p, "").get("ALERT_EMAIL") for p in rows), None)
    if free:
        placement(ctx, "ALERT_SPONSOR", "P1")
    r = ctx.request("POST", "/checkout", auth="fixture-agent",
                    body={"packageCode": "ALERT_SPONSOR", "listingId": ctx.fx("A1")["id"],
                          "propertyId": ctx.fx("A1")["id"]})
    a.problem(r, 409, "sold_out")
    if r.status == 201:
        ctx.made.setdefault("orders", []).append(dig(r.json, "orderId"))


@check("UAT-238", "teardown: ADMIN cancels the run's placements; free slots back; no UAT listing live",
       writes=True, run_last=True)
def _(ctx, a):
    placements = [p for p in ctx.made.get("placements", []) if p]
    cancelled = 0
    for pid in placements:
        try:
            r = ctx.request("POST", f"/admin/placements/{pid}/cancel", auth="admin",
                            body={"reason": f"UAT qa1-{ctx.run_id} UAT-238 teardown"})
        except NotRun as e:
            a.fail(f"cannot cancel {len(placements)} placements: {e}")
            break
        if r.status in (200, 204):
            cancelled += 1
        else:
            a.fail(f"admin cancel {pid}: HTTP {r.status} {r.text[:120]}")
    for lid in ctx.made.get("listings", []):
        r = ctx.request("DELETE", f"/properties/{lid}", auth="fixture-owner")
        if r.status not in (204, 404, 409):
            ctx.made.setdefault("listings-left", []).append(lid)
    a.note(f"cancelled {cancelled}/{len(placements)} placements; archived {len(ctx.made.get('listings', []))} "
           f"run listings")
    before = ctx.made.get("slots-before")
    if before is not None and placements:
        after = eventually(lambda: (lambda s: s if s == before else None)(free_slots(ctx)), seconds=20) \
            or free_slots(ctx)
        changed = {k: (before.get(k), after.get(k)) for k in set(before) | set(after) if before.get(k) != after.get(k)}
        a.that(not changed, f"free slots differ from before the run: {changed} (UAT-238)")
    live = [i for i in ctx.summaries(city=CITY, size=50, sort="NEWEST") if str(i.get("title", "")).startswith(
        f"UAT qa1-{ctx.run_id}")]
    a.that(not live, f"run listings still in search: {[i.get('id') for i in live]}")


def release_gate(results: list, on_sale: set[str]) -> runner.Result:
    """UAT-141: every package on sale needs a passing surface row in this run (or names the other suite's row)."""
    passed = {r.check.id.rsplit(".", 1)[-1] for r in results if r.status == "PASS"}
    problems, notes = [], []
    for package, surface in BOOST_SURFACES.items():
        if package not in on_sale:
            continue
        rows = SURFACE_ROWS.get(surface, [])
        local = [row for row in rows if "(" not in row]
        if local and not all(row in passed for row in local):
            problems.append(f"{package} is on sale but {surface} rows {[r for r in local if r not in passed]} "
                            f"did not pass: take {surface} out of NIVAS_PLACEMENT_SURFACES_LIVE (PL-10)")
        elif not local:
            notes.append(f"{package}: confirm {rows[0]}")
    check_ = LiveCheck("uat.placements.UAT-141", "UAT-141 release gate: every package on sale has a passing "
                       "surface row (PL-10)", lambda c, a: None, section="placements")
    status = "FAIL" if problems else "PASS"
    return runner.Result(check_, status, "; ".join(problems or notes))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--base-url", default=os.environ.get("NIVAS_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--allow-remote", action="store_true", help="allow a non-local stack (never production)")
    parser.add_argument("--fixtures", type=Path, help="seed-demo.py fixture manifest (default "
                                                      "$NIVAS_RUN_DIR/fixtures.json)")
    parser.add_argument("--read-only", action="store_true", help="no purchases or listings: gate and serve reads")
    parser.add_argument("--surfaces-live", default=os.environ.get("NIVAS_PLACEMENT_SURFACES_LIVE",
                                                                  DEFAULT_SURFACES_LIVE),
                        help="the stack's NIVAS_PLACEMENT_SURFACES_LIVE, for UAT-139")
    parser.add_argument("--email-enabled", action="store_true",
                        default=os.environ.get("NIVAS_EMAIL_PROVIDER", "logging") == "smtp",
                        help="the stack sends email (NIVAS_EMAIL_PROVIDER=smtp), for ALERT_SPONSOR's gate")
    parser.add_argument("--razorpay-stub", default=os.environ.get("NIVAS_RAZORPAY_STUB", "http://127.0.0.1:9109"))
    parser.add_argument("--only", help="comma-separated UAT rows, e.g. UAT-143,UAT-144")
    parser.add_argument("--junit")
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--list", action="store_true")
    args = parser.parse_args()
    pending = runner.load_pending(PENDING_FILE)
    if args.list:
        for c in CHECKS:
            wait = runner.waiting_on(pending, c.id)
            print(f"{c.id:32} {'write' if c.writes else 'read '} {c.title}" + (f"  [waiting on {wait}]" if wait
                                                                                 else ""))
        return 0
    # Never production; a non-local stack only with --allow-remote (read-only included: it signs in).
    uatlib.target_guard(args.base_url, args.allow_remote, "scripts/uat/placements.py")
    ctx = UatCtx(base_url=args.base_url.rstrip("/"), write=not args.read_only, run_id=uatlib.new_run_id(),
                 fixtures=uatlib.load_fixtures(args.fixtures),
                 webhook_secret=os.environ.get("NIVAS_WEBHOOK_SECRET") or uatlib.MOCK_WEBHOOK_DEV_SECRET,
                 razorpay_stub=args.razorpay_stub.rstrip("/"), script="uat/placements.py")
    ctx.surfaces_live = args.surfaces_live
    ctx.email_enabled = args.email_enabled
    checks = CHECKS
    if args.only:
        wanted = {f"uat.placements.{x.strip()}" for x in args.only.split(",")}
        checks = [c for c in CHECKS if c.id in wanted or c.id == "uat.placements.snapshot"
                  or c.id == "uat.placements.UAT-238"]
    print(f"placements UAT run {ctx.run_id} against {ctx.base_url} "
          f"({'read-only' if args.read_only else 'buys and tears down'})")
    try:
        results = runner.run_checks(ctx, checks, pending)
        try:
            on_sale = listed(ctx)
            gate = release_gate(results, on_sale)
            wait = runner.waiting_on(pending, gate.check.id)
            if wait:
                gate.status = {"FAIL": "PENDING", "PASS": "FIXED"}[gate.status]
                gate.waiting_on = wait
            if not args.only:
                results.append(gate)
        except (Stop, ConnectionError) as e:
            results.append(runner.Result(LiveCheck("uat.placements.UAT-141", "UAT-141 release gate",
                                                   lambda c, a: None), "NOTRUN", f"GET /packages failed: {e}"))
    except ConnectionError as e:
        print(f"cannot reach {ctx.base_url}: {e}", file=sys.stderr)
        return 2
    return uatlib.finish(ctx, results, args, PENDING_FILE.name, "uat-placements")


if __name__ == "__main__":
    sys.exit(main())
