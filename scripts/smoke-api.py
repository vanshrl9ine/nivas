#!/usr/bin/env python3
"""Nivas API smoke test (QA1-A; test-strategy §2.3). Python 3 standard library only.

    python3 scripts/smoke-api.py                                   # read-only, http://localhost:8080
    python3 scripts/smoke-api.py --base-url https://api.staging… --rc --junit smoke.xml
    python3 scripts/smoke-api.py --write                           # also a tagged write journey, cleaned up

A thin wiring check of a deployed stack, under 60 s: every service answers through the gateway, the public
read contracts hold (status codes, cache headers and 304, slugs and refs, sitemap feeds, places, promoted
serving, counting intake, media config, package gating), nothing internal is reachable at the edge, and no
anonymous body carries a phone number or an email address. The detailed contract lives in
scripts/contract (run.py); this script proves the wiring.

Output: one line per check, `PASS|FAIL|WARN|PENDING|FIXED|NOTRUN id title`, with the evidence on the next line,
then a summary. Checks whose ticket has not reached this stack are listed in scripts/contract/smoke-pending.json
and report PENDING ("waiting on …") instead of failing; a listed check that passes reports FIXED (delete its
line). Never list a check to hide a regression.

Read-only by default (the only mode allowed against production). --write registers two accounts and one listing
tagged `e2e+qa1-<runId>` / `E2E qa1-<runId>`, sends one signed-in enquiry, buys a plan through the signed mock
webhook, then archives the listing and deletes the accounts (or lists what QA1-C must clean) in a finally block.
--write is refused for a non-local host without --allow-remote, and always for $NIVAS_PROD_HOST.

Accounts for signed-in reads: the demo accounts on localhost, else NIVAS_CONTRACT_{SEEKER,OWNER}_EMAIL/_PASSWORD.

Production (QA1-M), after each deploy:

    python3 scripts/smoke-api.py --profile production --base-url https://api.nivas.in --web-url https://www.nivas.in \
        --paid-plans off [--readiness-url http://<monetization management address>/actuator/health/readiness]

runs only the anonymous GET checks (no sign-in, no POST, the test-data guard fails instead of warning) plus web
checks over HTTP: robots.txt, the sitemap index, one listing page, one landing, security headers, no
`X-Robots-Tag: noindex` on public pages, and readiness reporting `payments: enabled` only with --paid-plans on.
Any write flag (--write) is refused before a request is sent, and a guard refuses any request other than GET.
Exit codes: 0 ok, 1 a check failed (with --strict also PENDING/FIXED/NOTRUN; with --rc the test-data guard
fails instead of warning), 2 usage or connection error.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.parse
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent / "contract"))

from nivas_contract import pii, runner, testdata  # noqa: E402
from nivas_contract.runner import Asserter, LiveCheck, NotRun, Stop, dig  # noqa: E402

PENDING_FILE = Path(__file__).resolve().parent / "contract" / "smoke-pending.json"
LAUNCH_CITIES = ("bengaluru", "chennai", "delhi", "gurugram", "hyderabad", "mumbai", "noida", "pune")
TEST_TITLE = re.compile(r"^(QA|E2E|UAT|Webfix|Maximizer QA|Alert QA)", re.I)
ISO = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:?\d{2})$")
REF = re.compile(r"^[0-9abcdefghjkmnpqrstvwxyz]{8}$")
SLUG = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
ZERO_ID = "00000000-0000-4000-8000-000000000000"
DEFAULT_SURFACES_LIVE = "CITY_HOME_HERO,CITY_HOME_FEATURED,NATIONAL_HOME_HERO"
SURFACE_PACKAGES = {"BOOST_SEARCH": "SEARCH_TOP", "BOOST_LOCALITY": "LOCALITY_TOP", "SEARCH_SPOTLIGHT":
                    "SEARCH_SIDEBAR", "CONQUEST": "SIMILAR_RAIL", "ALERT_SPONSOR": "ALERT_EMAIL"}
MOCK_WEBHOOK_DEV_SECRET = "dev-only-webhook-secret-change-me"
RAZORPAY_WEBHOOK_DEV_SECRET = "dev-only-razorpay-webhook-secret-change-me"
FAKE_PHONE = "+919000000101"  # fake range used by every QA run (test-strategy §1 principle 6)


@dataclass
class SmokeCtx(runner.Ctx):
    rc: bool = False
    run_id: str = ""
    production: bool = False
    web_url: str | None = None
    paid_plans: str | None = None
    readiness_url: str | None = None
    anonymous: list = field(default_factory=list)
    every: list = field(default_factory=list)
    made: dict = field(default_factory=dict)

    def __post_init__(self):
        super().__post_init__()
        if self.production:
            guard_reads_only(self.client)

    def request(self, method, path, query=None, body=None, auth=None, headers=None, form=None):
        if self.production and auth:
            raise Stop("the production profile never signs in")
        r = super().request(method, path, query=query, body=body, auth=auth, headers=headers, form=form)
        self.every.append(r)
        # Public reads only: an anonymous POST such as sign-up legitimately answers with the caller's own data.
        if method == "GET" and not auth and "Authorization" not in (headers or {}):
            self.anonymous.append(r)
        return r

    def raw(self, method, path, data: bytes, headers: dict):
        """POST a raw body (webhooks sign the exact bytes)."""
        if self.production:
            raise Stop("the production profile sends no request other than GET")
        import urllib.request
        from nivas_contract.http import Headers, Response
        url = self.client.url(self.api(path))
        req = urllib.request.Request(url, data=data, method=method, headers=headers)
        t0 = time.monotonic()
        try:
            with urllib.request.urlopen(req, timeout=self.client.timeout) as resp:
                status, hdrs, raw = resp.status, list(resp.headers.items()), resp.read()
        except urllib.error.HTTPError as e:
            status, hdrs, raw = e.code, list(e.headers.items()) if e.headers else [], e.read() or b""
        r = Response(method, url, status, Headers(hdrs), raw.decode("utf-8", "replace"),
                     (time.monotonic() - t0) * 1000)
        self.every.append(r)
        return r

    # -- discovery helpers
    def launch_cities(self) -> list[str]:
        if "cities" not in self._cache:
            r = self.get("/places/cities")
            if r.status == 200 and isinstance(r.json, list) and r.json and isinstance(r.json[0], dict):
                self._cache["cities"] = [c.get("slug") for c in r.json if c.get("slug")]
            else:
                r = self.get("/localities/cities")
                names = r.json if r.status == 200 and isinstance(r.json, list) else []
                self._cache["cities"] = sorted({str(n).strip().lower() for n in names}) or list(LAUNCH_CITIES)
        return self._cache["cities"]

    def listing_id(self) -> str:
        return self.live_listing(city="mumbai").get("id") or self.live_listing().get("id")


def guard_reads_only(client) -> None:
    """Production: any request other than GET or HEAD is refused before it leaves (QA1-M)."""
    send = client.request

    def request(method, path, *args, **kwargs):
        if method.upper() not in ("GET", "HEAD"):
            raise Stop(f"the production profile is read-only: refused {method} {path} before sending it")
        return send(method, path, *args, **kwargs)
    client.request = request


# Anonymous GET-only checks that are safe and meaningful on production (QA1-M).
PRODUCTION_CHECKS = (
    "smoke.services.search", "smoke.services.listing", "smoke.services.monetization", "smoke.cities.unique",
    "smoke.places.cities", "smoke.home.city", "smoke.home.unknown-city", "smoke.cache.home",
    "smoke.status.unknown-listing", "smoke.status.malformed-id", "smoke.status.deep-page", "smoke.detail.fields",
    "smoke.detail.no-pii", "smoke.seo.detail", "smoke.seo.resolve", "smoke.seo.gone", "smoke.sitemap.listings",
    "smoke.sitemap.buckets", "smoke.promoted.serve", "smoke.media.config", "smoke.packages.gating",
    "smoke.edge.internal-refused", "smoke.edge.prometheus", "smoke.edge.problem-json", "smoke.web.",
    "smoke.data.test-data-guard", "smoke.anon.no-pii", "smoke.edge.noindex",
)


def in_production_profile(cid: str) -> bool:
    return any(cid == p or (p.endswith(".") and cid.startswith(p)) for p in PRODUCTION_CHECKS)


CHECKS: list[LiveCheck] = []


def check(cid: str, title: str, writes: bool = False, last: bool = False):
    def deco(fn):
        CHECKS.append(LiveCheck(cid, title, fn, section=cid.split(".")[1], writes=writes, run_last=last))
        return fn
    return deco


def results_of(r) -> list[dict]:
    res = dig(r.json, "results", "content")
    return [i for i in res if isinstance(i, dict)] if isinstance(res, list) else []


# ---------------------------------------------------------------------------------------------- services
@check("smoke.services.search", "search-service answers: GET /search?city=mumbai has results")
def _(ctx, a):
    r = ctx.get("/search", {"city": "mumbai", "size": 5})
    a.status(r, 200)
    a.that(len(results_of(r)) > 0, "no Mumbai results")


@check("smoke.services.listing", "listing-service answers: a live listing's public detail is 200")
def _(ctx, a):
    lid = ctx.listing_id()
    r = ctx.get(f"/properties/{lid}")
    a.status(r, 200)
    a.that(dig(r.json, "id") == lid, f"detail id {dig(r.json, 'id')} != {lid}")


@check("smoke.services.monetization", "monetization-service answers: GET /packages is a non-empty list")
def _(ctx, a):
    r = ctx.get("/packages")
    a.status(r, 200)
    a.that(isinstance(r.json, list) and len(r.json) > 0, "no packages")


@check("smoke.services.identity", "identity-service answers: sign-in and GET /auth/me")
def _(ctx, a):
    r = ctx.get("/auth/me", auth="seeker")
    a.status(r, 200)
    a.that(bool(dig(r.json, "id") or dig(r.json, "email")), "no account in /auth/me")


@check("smoke.services.lead", "lead-service answers: GET /me/enquiries (signed in)")
def _(ctx, a):
    a.status(ctx.get("/me/enquiries", auth="seeker"), 200)


@check("smoke.services.engagement", "engagement-service answers: GET /saved-searches (signed in)")
def _(ctx, a):
    a.status(ctx.get("/saved-searches", auth="seeker"), 200)


@check("smoke.services.notification", "notification-service answers: GET /notifications (signed in)")
def _(ctx, a):
    a.status(ctx.get("/notifications", auth="seeker"), 200)


@check("smoke.services.analytics", "analytics-service answers: GET /analytics/overview (seller)")
def _(ctx, a):
    a.status(ctx.get("/analytics/overview", auth="owner"), 200)


@check("smoke.services.otp", "otp path answers through identity: an invalid phone is a 400 problem")
def _(ctx, a):
    r = ctx.request("POST", "/auth/otp/request", body={"phone": "123"})
    a.status(r, 400)
    a.that(r.content_type == "application/problem+json", f"Content-Type {r.content_type}")


# ---------------------------------------------------------------------------------------------- cities
@check("smoke.cities.unique", "every launch city is listed exactly once, one spelling each")
def _(ctx, a):
    r = ctx.get("/localities/cities")
    a.status(r, 200)
    names = [str(n).strip().lower() for n in (r.json or [])]
    dupes = sorted({n for n in names if names.count(n) > 1})
    a.that(not dupes, f"cities with more than one spelling: {dupes}")
    missing = [c for c in LAUNCH_CITIES if c not in names]
    a.that(not missing, f"launch cities missing from /localities/cities: {missing}")


@check("smoke.places.cities", "GET /places/cities: launch cities by lowercase slug; /places/resolve answers")
def _(ctx, a):
    r = ctx.get("/places/cities")
    a.status(r, 200)
    slugs = [dig(c, "slug") for c in (r.json or [])]
    a.that(all(isinstance(s, str) and SLUG.match(s) for s in slugs), f"bad city slugs: {slugs}")
    a.that(len(slugs) == len(set(slugs)), "a city slug repeats")
    a.that(all(c in slugs for c in LAUNCH_CITIES), f"launch cities missing: {set(LAUNCH_CITIES) - set(slugs)}")
    r2 = ctx.get("/places/resolve", {"city": "bengaluru"})
    a.status(r2, 200)
    a.that(dig(r2.json, "city", "slug") == "bengaluru", f"resolve gave {r2.short()}")


@check("smoke.search.suggest", "GET /search/suggest: 'bangalore' offers the city Bengaluru among at most 6 places")
def _(ctx, a):
    r = ctx.get("/search/suggest", {"q": "bangalore"})
    a.status(r, 200)
    a.that(isinstance(dig(r.json, "suggestions"), list), "no suggestions list")
    places = dig(r.json, "places") or []
    a.that(0 < len(places) <= 6, f"{len(places)} places")
    a.that(any(dig(p, "type") == "CITY" and dig(p, "citySlug") == "bengaluru" for p in places),
           f"no Bengaluru in {places}")


# ---------------------------------------------------------------------------------------------- home, status
@check("smoke.home.city", "GET /home/mumbai is 200 with sections")
def _(ctx, a):
    r = ctx.get("/home/mumbai")
    a.status(r, 200)
    a.that(isinstance(dig(r.json, "sections"), list), "no sections")


@check("smoke.home.unknown-city", "GET /home/atlantis is 404 city_not_found (not an empty 200 page)")
def _(ctx, a):
    a.problem(ctx.get("/home/atlantis"), 404, "city_not_found")


@check("smoke.cache.home", "home is publicly cacheable with an ETag, and If-None-Match gives 304")
def _(ctx, a):
    r = ctx.get("/home/mumbai")
    a.status(r, 200)
    a.cache(r, "public")
    a.conditional_304(ctx, r, "/home/mumbai")


@check("smoke.status.unknown-listing", "an unknown listing id is a 404 problem")
def _(ctx, a):
    r = ctx.get(f"/properties/{ZERO_ID}")
    a.status(r, 404)
    a.that(r.content_type == "application/problem+json", f"Content-Type {r.content_type}")


@check("smoke.status.malformed-id", "a malformed listing id is a 400 problem")
def _(ctx, a):
    a.problem(ctx.get("/properties/abc"), 400, "invalid_parameter")


@check("smoke.status.deep-page", "paging past the 10,000 window is 400 result_window_exceeded")
def _(ctx, a):
    a.problem(ctx.get("/search", {"city": "mumbai", "page": 1000, "size": 20}), 400, "result_window_exceeded")


# ---------------------------------------------------------------------------------------------- listing detail
@check("smoke.detail.fields", "the public detail has ref, slug, citySlug and seller.type (no owner block)")
def _(ctx, a):
    r = ctx.get(f"/properties/{ctx.listing_id()}")
    a.status(r, 200)
    b = r.json or {}
    for k in ("id", "title", "price", "images"):
        a.that(k in b, f"missing {k}")
    a.that(isinstance(b.get("ref"), str) and REF.match(b["ref"]), f"ref {b.get('ref')!r}")
    a.that(isinstance(b.get("slug"), str) and SLUG.match(b["slug"]), f"slug {b.get('slug')!r}")
    a.that(isinstance(b.get("citySlug"), str), f"citySlug {b.get('citySlug')!r}")
    a.that(dig(b, "seller", "type") in ("OWNER", "AGENT"), f"seller.type {dig(b, 'seller', 'type')!r}")
    a.that("owner" not in b, "the public detail still has an owner block")


@check("smoke.detail.no-pii", "anonymous public details (8 live listings) carry no phone number or email address")
def _(ctx, a):
    ids = []
    for item in ctx.summaries() + ctx.summaries(city="mumbai") + ctx.summaries(city="bengaluru"):
        if item.get("id") and item["id"] not in ids:
            ids.append(item["id"])
    if not ids:
        raise NotRun("no live listing found through GET /search")
    for lid in ids[:8]:
        r = ctx.get(f"/properties/{lid}")
        if r.status == 200:
            a.no_pii(r, f"detail {lid[:8]}")


@check("smoke.seo.detail", "SEO detail by ref: 200, public cache, ETag and 304, no personal data")
def _(ctx, a):
    ref = ctx.live_ref()
    r = ctx.get(f"/seo/listings/{ref}")
    a.status(r, 200)
    a.that(dig(r.json, "ref") == ref, f"ref {dig(r.json, 'ref')} != {ref}")
    a.cache(r, "public, max-age=60")
    a.no_pii(r, "SEO detail")
    a.conditional_304(ctx, r, f"/seo/listings/{ref}")


@check("smoke.seo.resolve", "resolve by id returns LIVE and the same ref")
def _(ctx, a):
    item = ctx.live_listing()
    r = ctx.get("/seo/listings/resolve", {"id": item["id"]})
    a.status(r, 200)
    a.that(dig(r.json, "state") == "LIVE", f"state {dig(r.json, 'state')!r}")
    if item.get("ref"):
        a.that(dig(r.json, "ref") == item["ref"], "resolve ref differs from the search card ref")


@check("smoke.seo.gone", "a closed listing's SEO detail is 410 listing_gone")
def _(ctx, a):
    ref = ctx.need_gone_ref()
    r = ctx.get(f"/seo/listings/{ref}")
    a.status(r, 410)
    a.that(dig(r.json, "code") == "listing_gone", f"code {dig(r.json, 'code')!r}")
    a.that(isinstance(dig(r.json, "citySlug"), str), "410 body has no citySlug")


# ---------------------------------------------------------------------------------------------- sitemaps
@check("smoke.sitemap.listings", "sitemap feed: index and first shard; 10 sampled refs answer 200")
def _(ctx, a):
    r = ctx.get("/seo/sitemap/listings")
    a.status(r, 200)
    a.cache(r, "public, max-age=900")
    shards = dig(r.json, "shards") or []
    a.that(bool(shards), "no shards")
    if not shards:
        return
    s = ctx.get(f"/seo/sitemap/listings/{shards[0].get('shard')}")
    a.status(s, 200)
    items = dig(s.json, "items") or []
    a.that(bool(items), "first shard is empty")
    for it in items:
        if not (REF.match(str(it.get("ref"))) and SLUG.match(str(it.get("slug")))
                and ISO.match(str(it.get("lastModified")))):
            a.fail(f"bad item {json.dumps(it)[:160]}")
            break
    for it in items[:10]:
        d = ctx.get(f"/seo/listings/{it.get('ref')}")
        if d.status != 200:
            a.fail(f"sitemap ref {it.get('ref')} answers {d.status}")


@check("smoke.sitemap.buckets", "sitemap buckets feed answers 200")
def _(ctx, a):
    r = ctx.get("/seo/sitemap/buckets")
    a.status(r, 200)
    a.that(isinstance(r.json, (dict, list)), "not JSON")


# ---------------------------------------------------------------------------------------------- placements, money, media
@check("smoke.promoted.serve", "promoted serve: 200, public cache, only ACTIVE listings matching the query")
def _(ctx, a):
    q = {"surfaces": "SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "bengaluru"}
    r = ctx.get("/search/promoted", q)
    a.status(r, 200)
    a.header(r, "Cache-Control", r"max-age=")
    items = (dig(r.json, "top") or []) + (dig(r.json, "sidebar") or [])
    a.that(isinstance(dig(r.json, "top"), list) and isinstance(dig(r.json, "sidebar"), list),
           "top/sidebar arrays missing")
    for it in items:
        lst = it.get("listing") or {}
        a.that(str(it.get("impressionToken", "")).startswith("v1."), "item without a v1 impression token")
        a.that(lst.get("listingType") == "RENT", f"served a {lst.get('listingType')} listing on a RENT query")
        a.that(str(lst.get("citySlug") or lst.get("city", "")).lower() == "bengaluru",
               f"served a listing in {lst.get('citySlug') or lst.get('city')}")
        d = ctx.get(f"/properties/{lst.get('id')}")
        a.that(d.status == 200, f"served listing {lst.get('id')} is not ACTIVE (detail {d.status})")
    a.no_pii(r, "promoted serve")
    a.note(f"{len(items)} promoted item(s) served")


@check("smoke.promoted.beacon", "counting intake: a forged token is 400 invalid_token, a bad batch 400")
def _(ctx, a):
    r = ctx.request("POST", "/analytics/promotion-events",
                    body={"pageViewId": str(uuid.uuid4()), "events": [{"token": "v1.e30.Zm9yZ2Vk",
                                                                       "type": "IMPRESSION"}]})
    a.problem(r, 400, "invalid_token")
    r2 = ctx.request("POST", "/analytics/promotion-events", body={"pageViewId": "not-a-uuid", "events": []})
    a.problem(r2, 400, "invalid_parameter")


@check("smoke.promoted.click", "click intake: refused without the edge key; with it a forged token is 400")
def _(ctx, a):
    body = {"token": "v1.e30.Zm9yZ2Vk", "userAgent": "Mozilla/5.0", "secFetchUser": "?1", "method": "GET"}
    r = ctx.request("POST", "/analytics/promotion-clicks", body=body)
    a.that(r.status in (401, 403), f"without the edge key: {r.short()}")
    if ctx.edge_key:
        r2 = ctx.request("POST", "/analytics/promotion-clicks", body=body,
                         headers={"X-Nivas-Edge-Key": ctx.edge_key})
        a.problem(r2, 400, "invalid_token")
    else:
        a.note("edge-key half not run (no --edge-key)")


@check("smoke.media.config", "GET /media/config tells the form whether uploads are on")
def _(ctx, a):
    r = ctx.get("/media/config")
    a.status(r, 200)
    a.that(isinstance(dig(r.json, "enabled"), bool), f"enabled {dig(r.json, 'enabled')!r}")


@check("smoke.packages.gating", "packages: no paid 'verified' claim; nothing on sale whose surface is not live")
def _(ctx, a):
    r = ctx.get("/packages")
    a.status(r, 200)
    pkgs = r.json if isinstance(r.json, list) else []
    for p in pkgs:
        text = f"{p.get('name', '')} {p.get('description', '')}".lower()
        a.that("verif" not in text, f"{p.get('code')} still mentions verification: {text[:80]!r}")
        a.that(p.get("autoVerify") in (None, False), f"{p.get('code')} autoVerify={p.get('autoVerify')}")
    live = {s.strip() for s in (os.environ.get("NIVAS_PLACEMENT_SURFACES_LIVE") or DEFAULT_SURFACES_LIVE).split(",")}
    # BE2-13 gates on the package's slotsPerSurface keys (tech-design's example also showed `surfaces`).
    def surfaces(p):
        return list(p.get("surfaces") or []) or list((p.get("slotsPerSurface") or {}).keys())
    a.that(all("surfaces" in p or "slotsPerSurface" in p for p in pkgs),
           "packages carry neither `slotsPerSurface` nor `surfaces` (BE2-13)")
    for p in pkgs:
        gated = [s for s in surfaces(p) if s not in live]
        a.that(not gated, f"{p.get('code')} is on sale but its surface {gated} is not live")
    for code, surface in SURFACE_PACKAGES.items():
        if surface not in live:
            a.that(not any(p.get("code") == code for p in pkgs), f"{code} listed although {surface} is not live")


# ---------------------------------------------------------------------------------------------- edge
@check("smoke.edge.internal-refused", "internal paths (OTP send, places, live placements) are 404 at the edge")
def _(ctx, a):
    for method, path in (("POST", "/internal/otp/send"), ("POST", "/internal/notifications/otp"),
                         ("GET", "/internal/places"), ("GET", "/internal/placements/live")):
        if ctx.production and method != "GET":
            continue  # read-only profile: the GET paths prove the same edge rule
        r = ctx.request(method, path, body={} if method == "POST" else None)
        a.that(r.status == 404, f"{method} {path} -> {r.status}")


@check("smoke.edge.prometheus", "metrics are not served at the edge (/actuator/prometheus is 404)")
def _(ctx, a):
    r = ctx.get("/actuator/prometheus", headers={"Accept": "*/*"})
    a.that(r.status == 404, f"GET /actuator/prometheus -> {r.status} ({len(r.raw)} bytes)")


@check("smoke.edge.problem-json", "the gateway's own 404 is a full problem+json body")
def _(ctx, a):
    r = ctx.get("/api/v1/smoke-no-such-endpoint")
    a.status(r, 404)
    a.that(r.content_type == "application/problem+json", f"Content-Type {r.content_type}")
    missing = [k for k in ("type", "title", "status", "detail", "code", "timestamp") if k not in (r.json or {})]
    a.that(not missing, f"problem body lacks {missing}")


# ---------------------------------------------------------------------------------------------- write journey
def _need_write_state(ctx, *keys):
    for k in keys:
        if k not in ctx.made:
            raise NotRun(f"an earlier write step did not produce {k}")


@check("smoke.write.register", "register a tagged owner and seeker", writes=True)
def _(ctx, a):
    pw = "Qa1-" + secrets.token_urlsafe(18)
    for role, label in (("OWNER", "owner"), ("SEEKER", "seeker")):
        email = f"e2e+qa1-{ctx.run_id}-{label}@nivas.test"
        r = ctx.request("POST", "/auth/register", body={"email": email, "password": pw, "role": role,
                                                       "fullName": f"E2E qa1 {label}"})
        a.status(r, 201)
        ctx._tokens[f"e2e-{label}"] = r.json["accessToken"]
        ctx.made.setdefault("accounts", []).append(email)
        ctx.made[f"{label}-email"] = email


@check("smoke.write.publish", "the owner publishes a listing and it reaches search", writes=True)
def _(ctx, a):
    _need_write_state(ctx, "owner-email")
    title = f"E2E qa1-{ctx.run_id} smoke 2 BHK"
    r = ctx.request("POST", "/properties", auth="e2e-owner", body={
        "title": title, "description": "Smoke-test listing, archived at the end of the run.",
        "listingType": "RENT", "propertyType": "APARTMENT", "price": 31000, "priceNegotiable": False,
        "bedrooms": 2, "bathrooms": 2, "balconies": 1, "furnishing": "SEMI_FURNISHED",
        "carpetAreaSqft": 900, "builtUpAreaSqft": 1100, "city": "Bengaluru", "state": "Karnataka",
        "pincode": "560034", "latitude": 12.9352, "longitude": 77.6245, "amenities": ["LIFT"],
        "images": [{"url": "https://images.unsplash.com/photo-1502672260266-1c1ef2d93688"}]})
    a.status(r, 201)
    lid = r.json["id"]
    ctx.made["listing"] = lid
    ctx.made["title"] = title
    ctx.request("PATCH", f"/properties/{lid}/status", auth="e2e-owner", body={"status": "PENDING_REVIEW"})
    p = ctx.request("PATCH", f"/properties/{lid}/status", auth="e2e-owner", body={"status": "ACTIVE"})
    a.status(p, 200)
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if any(i.get("id") == lid for i in results_of(ctx.get("/search", {"city": "bengaluru", "size": 20,
                                                                         "sort": "NEWEST"}))):
            return
        time.sleep(1)
    a.fail("the listing did not reach search within 20 s")


@check("smoke.write.enquiry", "a signed-in enquiry reaches the owner's leads", writes=True)
def _(ctx, a):
    _need_write_state(ctx, "listing", "seeker-email")
    lid = ctx.made["listing"]
    r = ctx.request("POST", f"/properties/{lid}/leads", auth="e2e-seeker", body={
        "name": "E2E qa1 seeker", "email": ctx.made["seeker-email"], "phone": FAKE_PHONE,
        "message": f"qa1 smoke enquiry {ctx.run_id}"})
    a.status(r, 201, 202)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        lr = ctx.get("/leads", auth="e2e-owner")
        body = lr.json
        rows = body if isinstance(body, list) else (dig(body, "content") or [])
        if any(str(x.get("propertyId")) == lid for x in rows if isinstance(x, dict)):
            return
        time.sleep(1)
    a.fail("the enquiry did not appear in the owner's GET /leads within 15 s")


@check("smoke.write.plan-purchase", "the owner buys LISTING_5 through a signed webhook", writes=True)
def _(ctx, a):
    _need_write_state(ctx, "owner-email")
    r = ctx.request("POST", "/checkout", auth="e2e-owner", body={"packageCode": "LISTING_5"},
                    headers={"Idempotency-Key": f"qa1-{ctx.run_id}-listing5"})
    if r.status == 409 and dig(r.json, "code") == "paid_plans_disabled":
        raise NotRun("paid plans are off on this stack (NIVAS_PAID_PLANS_ENABLED=false)")
    a.status(r, 201)
    ctx.made["order"] = dig(r.json, "orderId") or dig(r.json, "id")
    gw = dig(r.json, "gateway") or {}
    gw_order = gw.get("gatewayOrderId") or dig(r.json, "gatewayOrderId")
    if gw.get("name") == "razorpay":
        raise NotRun("the Razorpay gateway is configured: pay through scripts/stubs/razorpay_stub.py (QA1-K)")
    secret = os.environ.get("NIVAS_WEBHOOK_SECRET") or MOCK_WEBHOOK_DEV_SECRET
    raw = json.dumps({"id": f"evt_qa1{secrets.token_hex(6)}", "event": "payment.captured",
                      "payload": {"payment": {"entity": {"id": f"pay_qa1{secrets.token_hex(5)}",
                                                         "order_id": gw_order, "error_description": None}}}})
    sig = hmac.new(secret.encode(), raw.encode(), hashlib.sha256).hexdigest()
    w = ctx.raw("POST", "/payments/webhook", raw.encode(),
                {"Content-Type": "application/json", "X-Nivas-Signature": sig})
    a.status(w, 200)
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        e = ctx.get("/me/entitlements", auth="e2e-owner")
        if dig(e.json, "packageCode") == "LISTING_5":
            return
        time.sleep(1)
    a.fail("the entitlement did not become LISTING_5 within 15 s")


def cleanup(ctx: SmokeCtx) -> list[str]:
    """Archive what the run created and delete its accounts. Returns what could not be cleaned."""
    left = []
    lid = ctx.made.get("listing")
    if lid and not ctx.made.get("listing-archived"):
        r = ctx.request("DELETE", f"/properties/{lid}", auth="e2e-owner")
        if r.status in (200, 204):
            ctx.made["listing-archived"] = True
        else:
            left.append(f"listing {lid} (archive -> {r.status})")
    for label in ("seeker", "owner"):
        email = ctx.made.get(f"{label}-email")
        if not email or ctx.made.get(f"{label}-deleted"):
            continue
        r = ctx.request("DELETE", "/auth/me", auth=f"e2e-{label}")
        if r.status in (200, 204):
            ctx.made[f"{label}-deleted"] = True
        else:
            left.append(f"account {email} (no account deletion yet: HTTP {r.status}; QA1-C cleans e2e+qa1-*)")
    if ctx.made.get("order"):
        left.append(f"order {ctx.made['order']} (orders are kept; the account owns it)")
    ctx.made["left"] = left
    record_leftovers(ctx)
    return left


def record_leftovers(ctx: SmokeCtx) -> None:
    items = []
    for label in ("seeker", "owner"):
        if ctx.made.get(f"{label}-email") and not ctx.made.get(f"{label}-deleted"):
            items.append({"kind": "account", "email": ctx.made[f"{label}-email"]})
    if ctx.made.get("listing") and not ctx.made.get("listing-archived"):
        items.append({"kind": "listing", "id": ctx.made["listing"]})
    if ctx.made.get("order"):
        items.append({"kind": "order", "id": ctx.made["order"], "buyer": ctx.made.get("owner-email")})
    testdata.record_leftovers(ctx.run_id, ctx.base_url, "smoke-api.py", items)


@check("smoke.write.cleanup", "archive the run's listing; no residue of this run is left in search", writes=True)
def _(ctx, a):
    if not ctx.made:
        raise NotRun("the write journey created nothing")
    left = cleanup(ctx)
    for item in left:
        if item.startswith("listing"):
            a.fail(f"not cleaned: {item}")
        else:
            a.note(f"left for QA1-C: {item}")
    title = ctx.made.get("title")
    if title:
        deadline = time.monotonic() + 20
        while time.monotonic() < deadline:
            hits = [i for i in results_of(ctx.get("/search", {"q": title, "size": 20}))
                    if ctx.run_id in str(i.get("title"))]
            if not hits:
                break
            time.sleep(1)
        else:
            a.fail(f"listing titled {title!r} is still in search 20 s after archiving")
    if ctx.made.get("listing"):
        d = ctx.get(f"/properties/{ctx.made['listing']}")
        a.that(d.status in (404, 410), f"archived listing detail answers {d.status}")


# ---------------------------------------------------------------------------------------------- run-wide (last)
@check("smoke.data.test-data-guard", "no live test-data listing and no city outside the launch list "
                                     "(warning on staging, failure with --rc)", last=True)
def _(ctx, a):
    cities = set(ctx.launch_cities()) | set(LAUNCH_CITIES)
    seen = {}
    page, size = 0, 100
    while page < 20:  # one or two requests on today's data: search allows 60 a minute per IP
        r = ctx.get("/search", {"size": size, "page": page})
        if r.status == 400 and size == 100:
            size = 50
            continue
        a.status(r, 200)
        for i in results_of(r):
            seen[i.get("id")] = i
        if dig(r.json, "results", "hasNext") is not True:
            break
        page += 1
    bad_title = [i for i in seen.values() if TEST_TITLE.match(str(i.get("title") or ""))]
    bad_city = [i for i in seen.values() if str(i.get("citySlug") or i.get("city") or "").lower() not in cities]
    if bad_title:
        a.fail(f"{len(bad_title)} live test-data listing(s): " +
               ", ".join(f"{str(i.get('id'))[:8]} {str(i.get('title'))[:30]!r}" for i in bad_title[:6]))
    if bad_city:
        a.fail(f"{len(bad_city)} live listing(s) outside the launch cities: " +
               ", ".join(sorted({str(i.get('citySlug') or i.get('city')) for i in bad_city})[:6]))
    a.note(f"{len(seen)} live listings scanned")


@check("smoke.anon.no-pii", "no anonymous body in this run (other than the listing detail) has a phone or email",
       last=True)
def _(ctx, a):
    detail = re.compile(r"/api/v1/properties/[0-9a-f-]{36}(\?|$)")
    scanned = 0
    for r in list(ctx.anonymous):
        if detail.search(r.url) or not r.raw.strip():
            continue
        scanned += 1
        found = pii.pii_findings(r.json if r.json is not None else r.raw)
        if found:
            a.fail(f"{r.method} {r.url.split('?')[0]}: {found[0]}")
    a.note(f"{scanned} anonymous bodies scanned")


@check("smoke.edge.noindex", "every API response carries X-Robots-Tag: noindex", last=True)
def _(ctx, a):
    lacking = [r for r in ctx.every if "noindex" not in (r.headers.get("X-Robots-Tag") or "").lower()]
    a.that(not lacking, f"{len(lacking)} of {len(ctx.every)} responses lack X-Robots-Tag: noindex"
                        + (f" (first: {lacking[0].method} {lacking[0].url})" if lacking else ""))


# ---------------------------------------------------------------------------------------------- web (QA1-M)
LOC = re.compile(r"<loc>\s*([^<\s]+)\s*</loc>")
NOINDEX_META = re.compile(r"<meta[^>]+name=[\"']robots[\"'][^>]+content=[\"'][^\"']*noindex", re.I)
CANONICAL = re.compile(r"<link[^>]+rel=[\"']canonical[\"'][^>]*href=[\"']([^\"']+)", re.I)
JSON_LD = re.compile(r"<script[^>]+application/ld\+json[^>]*>(.*?)</script>", re.I | re.S)


def web(ctx, path_or_url: str):
    """GET a page of the website (never the API). Sitemap URLs are taken onto --web-url's host."""
    if not ctx.web_url:
        raise NotRun("needs --web-url (the website's address)")
    if "web" not in ctx._cache:
        from nivas_contract.http import Client
        ctx._cache["web"] = Client(ctx.web_url, timeout=15, user_agent="nivas-smoke/1 (QA1-M)")
        guard_reads_only(ctx._cache["web"])
    parsed = urllib.parse.urlparse(path_or_url)
    path = (parsed.path or "/") + (f"?{parsed.query}" if parsed.query else "")
    return ctx._cache["web"].request("GET", path, headers={"Accept": "text/html,application/xml;q=0.9,*/*;q=0.8"})


def indexable(a, r, what: str) -> None:
    a.that("noindex" not in (r.headers.get("X-Robots-Tag") or "").lower(), f"{what} sends X-Robots-Tag: noindex")
    a.that(not NOINDEX_META.search(r.raw), f"{what} has a robots noindex meta tag")


def sitemap_urls(ctx) -> list[str]:
    """Page URLs from the sitemap index and its children (at most 5 children read)."""
    if "web-sitemap" in ctx._cache:
        return ctx._cache["web-sitemap"]
    index = web(ctx, "/sitemap.xml")
    if index.status != 200:
        raise Stop(f"GET /sitemap.xml -> {index.status}")
    locs = LOC.findall(index.raw)
    pages = [u for u in locs if not re.search(r"\.xml(\?|$)", u)]
    for child in [u for u in locs if re.search(r"\.xml(\?|$)", u)][:5]:
        r = web(ctx, child)
        if r.status == 200:
            pages += LOC.findall(r.raw)
    ctx._cache["web-sitemap"] = pages
    return pages


@check("smoke.web.robots", "robots.txt: 200, names the sitemap, keeps /admin out, does not block the site")
def _(ctx, a):
    r = web(ctx, "/robots.txt")
    a.status(r, 200)
    lines = [ln.strip() for ln in r.raw.splitlines()]
    a.that(any(ln.lower().startswith("sitemap:") for ln in lines), "robots.txt names no sitemap")
    a.that(any(re.match(r"(?i)disallow:\s*/admin", ln) for ln in lines), "robots.txt does not disallow /admin")
    a.that(not any(re.fullmatch(r"(?i)disallow:\s*/", ln) for ln in lines), "robots.txt blocks the whole site")


@check("smoke.web.sitemap", "sitemap index: 200 XML with children; listing and landing URLs on the site's host")
def _(ctx, a):
    r = web(ctx, "/sitemap.xml")
    a.status(r, 200)
    a.that("xml" in r.content_type, f"/sitemap.xml is {r.content_type or 'untyped'}, not XML")
    pages = sitemap_urls(ctx)
    a.that(any("/properties/" in u for u in pages), "no listing page in the sitemaps read")
    a.that(any(re.search(r"/(rent|buy)/", u) for u in pages), "no landing page in the sitemaps read")
    hosts = {urllib.parse.urlparse(u).hostname for u in pages}
    a.that(len(hosts) <= 1, f"sitemap URLs on several hosts: {sorted(h or '' for h in hosts)[:4]}")
    a.note(f"{len(pages)} page URLs in the sitemaps read")


@check("smoke.web.listing", "one listing page from the sitemap: 200, indexable, canonical, JSON-LD without contacts")
def _(ctx, a):
    url = next((u for u in sitemap_urls(ctx) if "/properties/" in u), None)
    if not url:
        raise Stop("no listing page in the sitemap")
    r = web(ctx, url)
    a.status(r, 200)
    indexable(a, r, "the listing page")
    a.that(bool(CANONICAL.search(r.raw)), "the listing page has no canonical link")
    blocks = JSON_LD.findall(r.raw)
    a.that(bool(blocks), "the listing page has no JSON-LD")
    for b in blocks:
        found = pii.pii_findings(b)
        a.that(not found, f"JSON-LD carries personal data: {found[:1]}")


@check("smoke.web.landing", "one landing page from the sitemap: 200 and indexable")
def _(ctx, a):
    url = next((u for u in sitemap_urls(ctx) if re.search(r"/(rent|buy)/", u)), None)
    if not url:
        raise Stop("no landing page in the sitemap")
    r = web(ctx, url)
    a.status(r, 200)
    indexable(a, r, f"the landing {urllib.parse.urlparse(url).path}")
    a.that(bool(CANONICAL.search(r.raw)), "the landing has no canonical link")


@check("smoke.web.headers", "home page: indexable, nosniff, a referrer policy, HSTS on https")
def _(ctx, a):
    r = web(ctx, "/")
    a.status(r, 200)
    indexable(a, r, "the home page")
    a.that((r.headers.get("X-Content-Type-Options") or "").lower() == "nosniff", "no X-Content-Type-Options: nosniff")
    a.that(bool(r.headers.get("Referrer-Policy")), "no Referrer-Policy")
    if ctx.web_url.startswith("https://"):
        a.that("max-age=" in (r.headers.get("Strict-Transport-Security") or ""), "no Strict-Transport-Security")


@check("smoke.web.readiness", "readiness says payments enabled exactly when paid plans are on")
def _(ctx, a):
    if not ctx.readiness_url:
        raise NotRun("needs --readiness-url (monetization's readiness on its private management port)")
    if not ctx.paid_plans:
        raise NotRun("needs --paid-plans on|off (what this deploy is meant to have)")
    from nivas_contract.http import Client
    client = Client(ctx.readiness_url, timeout=10, user_agent="nivas-smoke/1 (QA1-M)")
    guard_reads_only(client)
    r = client.request("GET", "")
    a.status(r, 200)
    m = re.search(r'"payments"\s*:\s*"(enabled|disabled)"', r.raw)
    a.that(bool(m), "readiness does not report payments: enabled|disabled")
    if m:
        want = "enabled" if ctx.paid_plans == "on" else "disabled"
        a.that(m.group(1) == want, f"readiness says payments {m.group(1)}, this deploy should be {want}")
    a.that(not re.search(r"rzp_|https?://|secret", r.raw, re.I), "readiness shows a host, key or secret")


# ---------------------------------------------------------------------------------------------- main
def refuse_remote_write(base_url: str, write: bool, allow_remote: bool) -> None:
    if write:
        testdata.refuse_unsafe_target(base_url, allow_remote, "smoke-api.py --write")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default="http://localhost:8080")
    ap.add_argument("--write", action="store_true", help="also run the tagged write journey (cleaned up)")
    ap.add_argument("--allow-remote", action="store_true", help="allow --write against a non-local host")
    ap.add_argument("--rc", action="store_true", help="release candidate: the test-data guard fails, not warns")
    ap.add_argument("--strict", action="store_true", help="PENDING, FIXED and NOTRUN also fail the run")
    ap.add_argument("--gone-ref", default=os.environ.get("NIVAS_CONTRACT_GONE_REF"),
                    help="ref of a closed listing for the 410 check")
    ap.add_argument("--edge-key", default=os.environ.get("NIVAS_INTERNAL_API_KEY"),
                    help="X-Nivas-Edge-Key for the click-intake check (never printed)")
    ap.add_argument("--only", action="append", default=[], help="run checks whose id starts with this")
    ap.add_argument("--junit", help="write a JUnit XML report here")
    ap.add_argument("--list", action="store_true", help="list the checks with their pending ticket")
    ap.add_argument("--verbose", "-v", action="store_true")
    ap.add_argument("--profile", choices=("stack", "production"), default="stack",
                    help="production: anonymous GET checks and the web checks only (QA1-M)")
    ap.add_argument("--read-only", action="store_true", help="the default; stated for production runs")
    ap.add_argument("--web-url", default=os.environ.get("NIVAS_WEB_URL"), help="the website, for smoke.web.*")
    ap.add_argument("--paid-plans", choices=("on", "off"), help="whether this deploy sells paid plans")
    ap.add_argument("--readiness-url", help="monetization readiness URL on its private management port")
    args = ap.parse_args(argv)
    production = args.profile == "production"
    if production and args.write:
        print("refusing: --profile production is read-only; --write is not allowed (nothing was sent)",
              file=sys.stderr)
        return 2
    if args.read_only and args.write:
        print("refusing: --read-only and --write together (nothing was sent)", file=sys.stderr)
        return 2

    pending = runner.load_pending(PENDING_FILE)
    selected = [c for c in CHECKS if (in_production_profile(c.id) if production
                                      else not c.id.startswith("smoke.web.") or args.web_url)]
    if args.list:
        for c in (selected if production else CHECKS):
            w = runner.waiting_on(pending, c.id)
            print(f"{c.id:<34} {('waiting on ' + w) if w else 'expected to pass'}{' [--write]' if c.writes else ''}")
        unknown = runner.validate_pending_file(PENDING_FILE, {c.id for c in CHECKS})
        for k in unknown:
            print(f"smoke-pending.json {k}")
        return 1 if unknown else 0

    refuse_remote_write(args.base_url, args.write, args.allow_remote)
    run_id = datetime.now(timezone.utc).strftime("%Y%m%d%H%M") + "-" + secrets.token_hex(2)
    ctx = SmokeCtx(args.base_url, write=args.write, gone_ref=args.gone_ref, edge_key=args.edge_key,
                   rc=args.rc or production, run_id=run_id, production=production, web_url=args.web_url,
                   paid_plans=args.paid_plans, readiness_url=args.readiness_url)
    ctx.client.timeout = 10
    print(f"smoke run {run_id} against {args.base_url} ({'write' if args.write else 'read-only'}"
          f"{', production profile' if production else ''})")
    try:
        ctx.client.request("GET", "/api/v1/localities/cities")
    except ConnectionError as e:
        print(f"cannot reach {args.base_url}: {e}", file=sys.stderr)
        return 2
    checks = [c for c in selected if not args.only or any(c.id.startswith(o) for o in args.only)]
    t0 = time.monotonic()
    try:
        results = runner.run_checks(ctx, checks, pending)
    finally:
        if ctx.made and "left" not in ctx.made:
            left = cleanup(ctx)
            print("cleanup after an interrupted run; not cleaned: " + ("; ".join(left) or "nothing"))
    for r in results:
        if r.check.id == "smoke.data.test-data-guard" and r.status == "FAIL" and not ctx.rc:
            r.status = "WARN"
    counts = runner.report(results, verbose=args.verbose, pending_name="scripts/contract/smoke-pending.json")
    print(f"took {time.monotonic() - t0:.1f} s")
    if ctx.made.get("left"):
        print("left for QA1-C: " + "; ".join(ctx.made["left"]))
    if args.junit:
        runner.write_junit(results, args.junit, suite="nivas-smoke")
    bad = counts.get("FAIL", 0)
    if args.strict:
        bad += counts.get("PENDING", 0) + counts.get("FIXED", 0) + counts.get("NOTRUN", 0)
    if counts.get("FIXED"):
        print("Some pending checks now pass: remove them from scripts/contract/smoke-pending.json.")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
