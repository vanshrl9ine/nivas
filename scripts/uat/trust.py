#!/usr/bin/env python3
"""Trust, accounts and seeker API UAT (QA1-L), plus UAT-239 (DEC-64) and the P2-in rows UAT-240…246
(proposed-rows.md).

    python3 scripts/stubs/all_stubs.py &                       # SMS stub on 9119 (codes for verified phones)
    python3 scripts/uat/trust.py --sms-stub http://127.0.0.1:9119 --mailpit http://localhost:8025
    python3 scripts/uat/trust.py --read-only                   # seeker reads only: no account, no listing
    python3 scripts/uat/trust.py --only UAT-212,UAT-215 --junit trust.xml
    python3 scripts/uat/trust.py --list

Drives the API part of each row: reports and auto-hide (DEC-15/T-20: three signed-in reporters with a verified
phone), admin access, takedown/restore with its audit, moderation queues, publish checks, private address,
verified enquiries, agent RERA, account email/password/phone change and deletion, notification preferences,
GST billing; seeker APIs (relaxations, by-owner buckets, trending threshold, not-yet city); and the P2-in rows
(enquiries-only, map search, weekly digest, compare privacy, price-drop alerts, WhatsApp, commercial landings).
The web half of each row is qa2's (e2e/trust, e2e/account).

The stack's configuration cannot be read from outside, so flags describe it: --lead-otp on|off
(NIVAS_LEAD_OTP_REQUIRED with SMS enabled), --rera-states (NIVAS_RERA_REQUIRED_STATES), --email smtp|off,
--trending-min-views / --trending-min-listings, --whatsapp on|off. Phone codes come from the SMS stub's request
log (--sms-stub; the stack sends SMS through it); rows that need a code report NOTRUN without it. ADMIN rows use
NIVAS_CONTRACT_ADMIN_EMAIL/_PASSWORD. Accounts are fresh tagged ones (`e2e+qa1uat-<run>-<label>@nivas.test`, fake
phones +91 90000 001xx) recorded in the leftover manifest; listings are titled `UAT qa1-<run> …` and archived by
the teardown row. Never against production; a non-local stack needs --allow-remote. Rows whose ticket has not
reached the stack are listed in trust-pending.json. Exit codes as smoke-api.py.
"""
from __future__ import annotations

import argparse
import json
import os
import random
import re
import secrets
import sys
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import uatlib  # noqa: E402
from uatlib import Asserter, LiveCheck, NotRun, Stop, UatCtx, dig, items_of, stub_call  # noqa: E402

from nivas_contract import gstin, pii, runner  # noqa: E402

PENDING_FILE = Path(__file__).resolve().parent / "trust-pending.json"
GOOGLEBOT = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
CITY, LOCALITY = "bengaluru", "bengaluru-koramangala"
CONTACT_TEXT = ["Call 98 765 43210 after six", "Reach me on +91-98765-43210", "Phone nine eight seven six five four "
                "three two one zero", "Write to owner.qa1@example.com", "Photos at https://example.com/flat",
                "WhatsApp me for a visit"]
CHECKS: list[LiveCheck] = []


def check(row: str, title: str, writes: bool = True, run_last: bool = False):
    def register(fn):
        CHECKS.append(LiveCheck(f"uat.trust.{row}", f"{row} {title}", fn, section="trust", writes=writes,
                                run_last=run_last))
        return fn
    return register


# -------------------------------------------------------------------------------------------- accounts

def sms_count(ctx, phone: str) -> int:
    """How many messages the SMS stub has received for the number (codes from earlier runs stay in its log)."""
    if not ctx.sms_stub:
        raise NotRun("needs phone codes: pass --sms-stub (the stack must send SMS through scripts/stubs)")
    return len(stub_call(ctx.sms_stub, "GET", "/__requests?" + urllib.parse.urlencode({"to": phone})) or [])


def phone_code(ctx, phone: str, seconds: float = 20, after: int = 0) -> str:
    """The 6-digit code in the newest SMS the stub received for the number, among messages after the first `after`."""
    if not ctx.sms_stub:
        raise NotRun("needs phone codes: pass --sms-stub (the stack must send SMS through scripts/stubs)")
    deadline = time.monotonic() + seconds
    while True:
        got = (stub_call(ctx.sms_stub, "GET", "/__requests?" + urllib.parse.urlencode({"to": phone})) or [])[after:]
        codes = [m for m in (re.findall(r"\b(\d{6})\b", g.get("body") or "") for g in got) if m]
        if codes:
            return codes[-1][-1]
        if time.monotonic() > deadline:
            raise Stop(f"no code for {phone[:6]}…{phone[-2:]} reached the SMS stub within {seconds:.0f} s")
        time.sleep(0.5)


def fake_phones(ctx) -> list[str]:
    """The run's fake numbers in +91 90000 001[20-99], shuffled so parallel runs rarely collide."""
    if "phones" not in ctx._cache:
        pool = [f"+9190000001{n:02d}" for n in range(20, 100)]
        random.Random(ctx.run_id).shuffle(pool)
        ctx._cache["phones"] = pool
    return ctx._cache["phones"]


def phone_only_numbers(ctx) -> list[str]:
    """UAT-224's own fake numbers, +91 90000 03000-03999: every run leaves a phone-only account behind (there is no
    account deletion yet), and the shared 80-number pool above ran out of fresh numbers on the RC stack."""
    if "phone-only-numbers" not in ctx._cache:
        pool = [f"+919000003{n:03d}" for n in range(1000)]
        random.Random(f"{ctx.run_id}-phone-only").shuffle(pool)
        ctx._cache["phone-only-numbers"] = pool
    return ctx._cache["phone-only-numbers"]


def account(ctx, label: str, role: str = "SEEKER") -> str:
    """Auth key of a fresh tagged account (unverified phone)."""
    return ctx.register_tagged(label, role)


def verified(ctx, label: str, role: str = "SEEKER") -> tuple[str, str]:
    """(auth key, phone) of a tagged account whose phone is verified through the SMS stub."""
    key = account(ctx, label, role)
    cached = ctx._cache.get(f"verified:{key}")
    if cached:
        return key, cached
    for phone in fake_phones(ctx):
        if phone in ctx._cache.setdefault("phones-used", set()):
            continue
        ctx._cache["phones-used"].add(phone)
        before = sms_count(ctx, phone)
        r = ctx.request("POST", "/auth/me/phone/request", auth=key, body={"phone": phone})
        otp_limit(r, f"phone code for {label}")
        if r.status == 409:
            continue  # verified by an earlier run's account (before review B3-W1-3)
        if r.status == 503:
            raise NotRun("SMS is disabled on this stack (503 sms_unavailable)")
        if r.status not in (200, 202):
            raise Stop(f"phone request for {label}: HTTP {r.status} {r.text[:200]}")
        try:
            code = phone_code(ctx, phone, seconds=10, after=before)
        except Stop:
            continue  # B3-W1-3: 202 but no code when another account holds the number
        v = ctx.request("POST", "/auth/me/phone/verify", auth=key, body={"phone": phone, "code": code})
        if v.status == 409:
            continue  # phone_in_use, answered at verify since B3-W1-3
        if v.status != 200 or not dig(v.json, "phoneVerified"):
            raise Stop(f"phone verify for {label}: HTTP {v.status} {v.text[:200]}")
        ctx._cache[f"verified:{key}"] = phone
        # lead and listing read "phone verified" from their replicas of identity (nivas.user.v1), 0.2-1 s behind;
        # a reveal or report sent sooner is treated as unverified (W3-QA1-BE3-3, W3-QA1-BE1-1).
        time.sleep(2)
        return key, phone
    raise Stop("every fake number +91 90000 001[20-99] is already verified on another account; run cleanup")


def me(ctx, key: str) -> dict:
    r = ctx.get("/auth/me", auth=key)
    return r.json if r.status == 200 and isinstance(r.json, dict) else {}


def listing_body(ctx, label: str, **over) -> dict:
    body = {"title": f"UAT qa1-{ctx.run_id} {label} 2 BHK", "description": "UAT listing for the trust run; "
            "archived at the end of the run. Bright rooms, quiet lane, five minutes from the metro.",
            "listingType": "RENT", "propertyType": "APARTMENT", "price": 38000, "priceNegotiable": False,
            "bedrooms": 2, "bathrooms": 2, "balconies": 1, "furnishing": "SEMI_FURNISHED", "carpetAreaSqft": 900,
            "builtUpAreaSqft": 1100, "city": "Bengaluru", "state": "Karnataka", "pincode": "560034",
            "latitude": 12.935223, "longitude": 77.624481, "addressLine": "12, 5th Cross, Koramangala 4th Block",
            "amenities": ["LIFT"],
            # One photo link per listing (a link reused by another seller is AUTO_FLAGGED). Not a query string:
            # a pasted link with ? or # is refused with image_url_has_query (be1).
            "images": [{"url": f"https://images.unsplash.com/photo-1502672260266-1c1ef2d93688-qa1-"
                               f"{ctx.run_id}-{label}"}]}
    if "localityId" not in over and over.get("city", "Bengaluru") == "Bengaluru":
        loc = koramangala(ctx)
        if loc:
            body["localityId"] = loc  # the same-home check (DEC-99 c) compares only listings with a locality
    body.update(over)
    return body


def koramangala(ctx) -> str | None:
    """Bengaluru's Koramangala locality id, read once from /localities."""
    if "koramangala" not in ctx._cache:
        r = ctx.get("/localities", query={"city": "Bengaluru"})
        ids = [l.get("id") for l in (r.json if isinstance(r.json, list) else []) if l.get("name") == "Koramangala"]
        ctx._cache["koramangala"] = ids[0] if ids else None
    return ctx._cache["koramangala"]


def draft(ctx, owner: str, label: str, **over) -> str:
    if "price" not in over:
        # A seller's run listings share the locality, deal, type and BHK, so each gets a price 10 % above the
        # last, or the same-home check (DEC-99 c) refuses the second one as duplicate_own_listing.
        n = sum(1 for o, _ in ctx.made.get("listings", []) if o == owner)
        over["price"] = int(round(38000 * 1.1 ** n, -2))
    r = ctx.request("POST", "/properties", auth=owner, body=listing_body(ctx, label, **over))
    if r.status != 201:
        raise Stop(f"could not create listing {label}: HTTP {r.status} {r.text[:200]}")
    lid = r.json["id"]
    ctx.made.setdefault("listings", []).append((owner, lid))
    return lid


def publish(ctx, owner: str, lid: str, **extra):
    """PATCH status to ACTIVE (via PENDING_REVIEW); returns the last response."""
    ctx.request("PATCH", f"/properties/{lid}/status", auth=owner, body={"status": "PENDING_REVIEW"})
    return ctx.request("PATCH", f"/properties/{lid}/status", auth=owner, body={"status": "ACTIVE", **extra})


def seller(ctx, label: str, role: str = "OWNER", verify: bool = False) -> str:
    """A tagged seller with LISTING_5 bought, so it can publish more than one listing.

    verify: also OTP-verify its phone through the SMS stub. DEC-64: a reveal shows only a verified seller's
    number, so every row that expects a successful reveal uses a verified seller."""
    key = verified(ctx, label, role)[0] if verify else account(ctx, label, role)
    if f"plan:{key}" not in ctx._cache:
        try:
            ctx._cache[f"plan:{key}"] = ctx.pay(Asserter(), key, "LISTING_5")
            # listing-service learns the plan from monetization's event, under a second later; a second publish
            # sent sooner meets the free plan's 409 (W3-QA1-BE1-3).
            time.sleep(2)
        except NotRun:
            ctx._cache[f"plan:{key}"] = None  # paid plans off: the free plan publishes one listing
    return key


def live_listing(ctx, owner: str, label: str, **over) -> str:
    lid = draft(ctx, owner, label, **over)
    r = publish(ctx, owner, lid)
    if r.status != 200:
        raise Stop(f"could not publish {label}: HTTP {r.status} {r.text[:200]}")
    return lid


def ref_of(ctx, owner: str, lid: str) -> str:
    return dig(ctx.get(f"/properties/{lid}/manage", auth=owner).json, "ref") or ""


def wait_status(ctx, path: str, expected: tuple, seconds: float = 60, **kw):
    deadline = time.monotonic() + seconds
    while True:
        r = ctx.get(path, **kw)
        if r.status in expected or time.monotonic() > deadline:
            return r
        time.sleep(1)


def notifications(ctx, key: str) -> list[dict]:
    return items_of(ctx.get("/notifications", auth=key, query={"size": 50}).json)


def wait_notification(ctx, key: str, template: str, seconds: float = 60) -> dict | None:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        for n in notifications(ctx, key):
            if template in (n.get("template") or ""):
                return n
        time.sleep(2)
    return None


def otp_limit(r, what: str) -> None:
    """A code request refused 429 rate_limited is the per-IP/per-number allowance (§3.7) that earlier rows of one
    runner spent: the environment, not the product, so the row is not run (as for reports)."""
    if r.status == 429:
        raise NotRun(f"{what}: this runner's code-request allowance is spent (429 {dig(r.json, 'code')}); rerun the "
                     f"row with --only after {r.headers.get('Retry-After') or '?'} s")


def report(ctx, lid: str, key: str | None, reason: str = "FRAUD_ADVANCE_PAYMENT", flood: bool = False):
    """POST a report. Every report, signed in or not, takes from 5 an hour per IP (§3.13), and one runner has one
    IP: a signed-in report refused for that is the environment, not the product, so the row is not run."""
    r = ctx.request("POST", f"/properties/{lid}/reports", auth=key,
                    body={"reason": reason, "details": f"UAT qa1-{ctx.run_id}: asked for a deposit before a visit"})
    if r.status == 429 and not flood:
        raise NotRun(f"this runner's report allowance (5 an hour per IP, §3.13) is spent; rerun the row with --only "
                     f"after {r.headers.get('Retry-After') or '?'} s (UAT-212-flood spends it on purpose, so it runs last)")
    return r


def max_decimals(value) -> int:
    text = repr(float(value)) if isinstance(value, (int, float)) else str(value)
    return len(text.split(".", 1)[1].rstrip("0")) if "." in text else 0


def coordinates(node, path="") -> list[tuple[str, float]]:
    """Every latitude/longitude-like number in a JSON value, with its path."""
    out = []
    if isinstance(node, dict):
        for k, v in node.items():
            if k.lower() in ("lat", "lon", "lng", "latitude", "longitude") and isinstance(v, (int, float)):
                out.append((f"{path}.{k}", v))
            else:
                out.extend(coordinates(v, f"{path}.{k}"))
    elif isinstance(node, list):
        for i, v in enumerate(node):
            out.extend(coordinates(v, f"{path}[{i}]"))
    return out


# ------------------------------------------------------------------------------------- reports (F-24)

@check("UAT-212", "reports: repeat 409, three verified signed-in reporters auto-hide, anonymous flood 429")
def _(ctx, a):
    owner = seller(ctx, "reported-owner")
    lid = live_listing(ctx, owner, "reported")
    ref = ref_of(ctx, owner, lid)
    boost_on_hold(ctx, owner, lid)  # for UAT-212-hold (DEC-96/100): a paid placement the hold must pause
    reporters = [verified(ctx, f"reporter{i}")[0] for i in range(3)]
    a.status(report(ctx, lid, reporters[0]), 202)
    a.problem(report(ctx, lid, reporters[0]), 409, "already_reported")
    a.status(report(ctx, lid, reporters[1]), 202)
    a.that(ctx.get(f"/properties/{lid}").status == 200, "two reports already hid the listing (needs three)")
    a.status(report(ctx, lid, reporters[2]), 202)
    gone = wait_status(ctx, f"/seo/listings/{ref}", (404,), seconds=60)
    a.that(gone.status == 404, f"three verified reporters: SEO detail still {gone.status} after 60 s (DEC-15)")
    a.that(ctx.get(f"/properties/{lid}").status == 404, "the public detail still answers after the auto-hide")
    # Search follows the hide through Kafka (0.8 s on the RC2 stack); the detail and SEO reads are immediate.
    deadline = time.monotonic() + 30
    while True:
        hits = items_of(ctx.get("/search", query={"city": CITY, "size": 100, "q": ctx.run_id}).json)
        if all(h.get("id") != lid for h in hits) or time.monotonic() > deadline:
            break
        time.sleep(1)
    a.that(all(h.get("id") != lid for h in hits), "the auto-hidden listing is still in search after 30 s")
    a.that(wait_notification(ctx, owner, "moderation.report_received", 30) is not None,
           "the seller got no moderation.report_received notice")
    ctx._cache["reported"] = (owner, lid, ref, reporters)


def boost_on_hold(ctx, owner: str, lid: str) -> None:
    """Buy BOOST_SEARCH for the listing UAT-212 is about to hide; UAT-212-hold reads its pause."""
    time.sleep(2)  # monetization's listing replica (nivas.listing.v1) must know the listing first
    try:
        ctx._cache["hold-order"] = ctx.pay(Asserter(), owner, "BOOST_SEARCH", lid)
    except (NotRun, Stop) as e:
        ctx._cache["hold-order-skip"] = str(e)[:200]


@check("UAT-212-hold", "report hold: a paid placement pauses, keeps its slot; restore refused 409 "
       "publish_check_failed while a twin is live, then resumes it (DEC-96/100, DEC-99a, B1-W3-1)")
def _(ctx, a):
    held = ctx._cache.get("reported")
    if not held:
        raise NotRun("needs UAT-212 to have hidden its listing")
    owner, lid, ref, _ = held
    order = ctx._cache.get("hold-order")
    if order:
        oid = order.get("id") or order.get("orderId")

        def paused():
            o = ctx.order(owner, oid)
            rows = [p for p in o.get("placements") or [] if isinstance(p, dict)]
            return o if rows and all(p.get("pausedFrom") for p in rows) else None
        o = eventually_dict(paused, 30) or ctx.order(owner, oid)
        rows = [p for p in o.get("placements") or [] if isinstance(p, dict)]
        a.that(bool(rows) and all(p.get("pausedFrom") for p in rows),
               f"the hold did not pause the placement (DEC-96 a): {[(p.get('status'), p.get('pausedFrom')) for p in rows]}")
        a.that(all(p.get("status") not in ("RELEASED", "CANCELLED") for p in rows),
               f"the hold released the placement instead of pausing it: {[p.get('status') for p in rows]}")
        a.that(not o.get("creditNotes"), f"a credit note at hold time (DEC-96 a): {o.get('creditNotes')}")
    else:
        a.note(f"placement part NOTRUN: {ctx._cache.get('hold-order-skip') or 'no BOOST_SEARCH order'}")
    # B1-W3-1 / DEC-99a (a): while the listing is held its seller publishes a twin (allowed: the held one is
    # not ACTIVE); a moderator's restore must then refuse 409 publish_check_failed and change nothing.
    twin = draft(ctx, owner, "reported-twin", price=int(float(dig(ctx.get(f"/properties/{lid}/manage", auth=owner).json,
                                                                "price") or 38000)))
    a.status(publish(ctx, owner, twin), 200)
    r = ctx.request("POST", f"/admin/listings/{lid}/restore", auth="admin", body={})
    a.problem(r, 409, "publish_check_failed")
    a.that("duplicate_own_listing" in r.text, f"the restore refusal does not name duplicate_own_listing: {r.text[:200]}")
    a.that(ctx.get(f"/properties/{lid}").status == 404, "a refused restore brought the listing back")
    a.status(ctx.request("DELETE", f"/properties/{twin}", auth=owner), 204)
    a.status(ctx.request("POST", f"/admin/listings/{lid}/restore", auth="admin", body={}), 200)
    back = wait_status(ctx, f"/properties/{lid}", (200,), seconds=30)
    a.that(back.status == 200, f"public detail {back.status} after the restore")
    if order:
        resumed = eventually_dict(lambda: (lambda o: o if all(not p.get("pausedFrom")
                                                              for p in o.get("placements") or []) else None)(
            ctx.order(owner, oid)), 30)
        a.that(resumed is not None, "the restore did not resume the paused placement (DEC-96 d)")


def eventually_dict(probe, seconds: float):
    deadline = time.monotonic() + seconds
    while True:
        value = probe()
        if value or time.monotonic() >= deadline:
            return value
        time.sleep(1)


@check("UAT-212-flood", "reports: an anonymous flood from one IP is refused 429 and hides nothing", run_last=True)
def _(ctx, a):
    # Anonymous reports only raise priority; past 5 an hour from one IP they are refused. Run last: it spends this
    # runner's report allowance, which the signed-in report rows (UAT-212, 215, 216) need.
    owner = seller(ctx, "flood-owner")
    other = live_listing(ctx, owner, "flooded")
    statuses = [report(ctx, other, None, "OTHER", flood=True).status for _ in range(7)]
    a.that(429 in statuses, f"7 anonymous reports from one IP were never limited: {statuses}")
    a.that(ctx.get(f"/properties/{other}").status == 200, "anonymous reports hid a listing (DEC-15)")


# --------------------------------------------------------------------------------- admin (F-25, BE1-15)

ADMIN_CALLS = [("GET", "/admin/listing-reports", {"status": "OPEN"}, None),
               ("GET", "/admin/moderation/queue", {"type": "REPORTS"}, None),
               ("GET", "/admin/moderation/queue", {"type": "NEW_SELLERS"}, None),
               ("GET", "/admin/moderation/queue", {"type": "AUTO_FLAGGED"}, None),
               ("GET", "/admin/moderation/audit", {"listingId": "{lid}"}, None),
               ("POST", "/admin/listings/{lid}/acknowledge", None, {}),
               ("POST", "/admin/listings/{lid}/takedown", None, {"reasonCode": "OTHER", "note": "access check"}),
               ("POST", "/admin/listings/{lid}/restore", None, {}),
               ("POST", "/admin/listings/{lid}/reports/dismiss", None, {"note": "access check"}),
               ("POST", "/admin/users/{uid}/deactivate", None, {}),
               ("POST", "/admin/users/{uid}/seller-type", None, {"sellerType": "AGENT", "reason": "access check"}),
               ("POST", "/admin/placements/{uid}/cancel", None, {"reason": "access check"}),
               ("POST", "/admin/alerts/run", {"frequency": "DAILY"}, None)]


@check("UAT-214", "admin access: every admin API 403 for a seeker and 401 anonymous; ADMIN reads 200")
def _(ctx, a):
    seeker = account(ctx, "plain-seeker")
    owner = seller(ctx, "access-owner")
    lid = live_listing(ctx, owner, "access")
    uid = dig(me(ctx, seeker), "id") or "00000000-0000-0000-0000-000000000000"
    for method, path, query, body in ADMIN_CALLS:
        p = path.format(lid=lid, uid=uid)
        q = {k: v.format(lid=lid) for k, v in (query or {}).items()}
        a.that(ctx.request(method, p, query=q, body=body, auth=seeker).status == 403, f"{method} {p} as a seeker "
               "is not 403")
        a.that(ctx.request(method, p, query=q, body=body).status == 401, f"{method} {p} anonymous is not 401")
    a.that(ctx.get(f"/properties/{lid}").status == 200, "an access check changed the listing")
    for method, path, query, _ in ADMIN_CALLS:
        if method == "GET":
            r = ctx.get(path, query={k: v.format(lid=lid) for k, v in (query or {}).items()}, auth="admin")
            a.that(r.status == 200, f"GET {path} as ADMIN: HTTP {r.status}")


@check("UAT-215", "takedown: 410 within 60 s, audit row, seller and reporter notices; restore brings it back")
def _(ctx, a):
    owner = seller(ctx, "takedown-owner")
    lid = live_listing(ctx, owner, "takedown")
    ref = ref_of(ctx, owner, lid)
    reporter, _ = verified(ctx, "takedown-reporter")
    a.status(report(ctx, lid, reporter), 202)
    r = ctx.request("POST", f"/admin/listings/{lid}/takedown", auth="admin",
                    body={"reasonCode": "FRAUD", "note": f"UAT qa1-{ctx.run_id} takedown"})
    a.status(r, 200)
    gone = wait_status(ctx, f"/seo/listings/{ref}", (410,), seconds=60)
    a.that(gone.status == 410, f"SEO detail {gone.status} 60 s after takedown, expected 410")
    audit = items_of(ctx.get("/admin/moderation/audit", query={"listingId": lid}, auth="admin").json)
    row = next((x for x in audit if (x.get("action") or "").upper() == "TAKEDOWN"), None)
    a.that(row is not None, f"no TAKEDOWN audit row: {json.dumps(audit)[:300]}")
    if row:
        a.that(bool(row.get("adminId")) and bool(row.get("at")), "audit row lacks who or when")
        a.that(row.get("reasonCode") == "FRAUD" and ctx.run_id in (row.get("note") or ""), "audit row lacks why")
    notice = wait_notification(ctx, owner, "moderation.takedown", 30)
    a.that(notice is not None, "the seller got no moderation.takedown notice")
    if notice:
        text = json.dumps(notice).lower()
        # The notice states the FRAUD reason in plain words ("it looked like a scam, for example …"), not the code.
        a.that("fraud" in text or "scam" in text, "the takedown notice does not give the reason")
        a.that("appeal" in text or "policy" in text, "the takedown notice has no policy link or appeal route")
    outcome = wait_notification(ctx, reporter, "moderation.report_outcome", 30)
    a.that(outcome is not None and "action taken" in json.dumps(outcome).lower(),
           "the reporter did not hear 'Action taken'")
    a.status(ctx.request("POST", f"/admin/listings/{lid}/restore", auth="admin", body={}), 200)
    back = wait_status(ctx, f"/seo/listings/{ref}", (200,), seconds=60)
    a.that(back.status == 200, f"SEO detail {back.status} after restore, expected 200")


@check("UAT-216", "queues: first listing in NEW_SELLERS and live; dismiss; relabel to agent; deactivate")
def _(ctx, a):
    newbie = account(ctx, "first-seller", "OWNER")
    lid = live_listing(ctx, newbie, "first")
    deadline, found = time.monotonic() + 60, None
    while found is None and time.monotonic() < deadline:
        queue = items_of(ctx.get("/admin/moderation/queue", query={"type": "NEW_SELLERS", "size": 100},
                                 auth="admin").json)
        found = next((q for q in queue if dig(q, "listing", "id") == lid), None)
        time.sleep(0 if found else 2)
    a.that(found is not None, "a new seller's first listing is not in NEW_SELLERS within 60 s")
    a.that(ctx.get(f"/properties/{lid}").status == 200, "the first listing is not live while queued")
    reports = items_of(ctx.get("/admin/moderation/queue", query={"type": "REPORTS", "size": 50}, auth="admin").json)
    for item in reports:
        a.that("overdue" in item and "dueBy" in item, "queue items lack overdue/dueBy (T-21 clocks)")
        break
    reporter = account(ctx, "dismissed-reporter")
    a.status(report(ctx, lid, reporter, "WRONG_PRICE"), 202)
    a.status(ctx.request("POST", f"/admin/listings/{lid}/reports/dismiss", auth="admin",
                         body={"note": f"UAT qa1-{ctx.run_id} no action"}), 204)
    outcome = wait_notification(ctx, reporter, "moderation.report_outcome", 30)
    a.that(outcome is not None and "no action" in json.dumps(outcome).lower(), "the reporter did not hear "
           "'No action'")
    uid = dig(me(ctx, newbie), "id")
    a.status(ctx.request("POST", f"/admin/users/{uid}/seller-type", auth="admin",
                         body={"sellerType": "AGENT", "reason": f"UAT qa1-{ctx.run_id} relabel"}), 200)
    ref = ref_of(ctx, newbie, lid)
    deadline, seller_type = time.monotonic() + 60, None
    while time.monotonic() < deadline and seller_type != "AGENT":
        seller_type = dig(ctx.get(f"/seo/listings/{ref}").json, "seller", "type")
        time.sleep(0 if seller_type == "AGENT" else 2)
    a.that(seller_type == "AGENT", f"after relabel the listing shows seller type {seller_type}")
    a.status(ctx.request("POST", f"/admin/users/{uid}/deactivate", auth="admin", body={}), 204)
    email = f"e2e+qa1uat-{ctx.run_id}-first-seller@nivas.test"
    login = ctx.client.request("POST", "/api/v1/auth/login", body={"email": email, "password": "wrong-on-purpose"})
    a.that(login.status in (401, 403), f"sign-in of a deactivated seller: HTTP {login.status}")
    hidden = wait_status(ctx, f"/properties/{lid}", (404, 410), seconds=60)
    a.that(hidden.status in (404, 410), f"a deactivated seller's listing still answers {hidden.status}")


# ------------------------------------------------------------------------------ publish checks (F-26)

@check("UAT-217", "contact details at publish: 400 contact_details_in_text; draft stays draft; live edit refused")
def _(ctx, a):
    owner = seller(ctx, "contact-owner")
    for i, text in enumerate(CONTACT_TEXT):
        lid = draft(ctx, owner, f"contact{i}", description=f"Spacious and bright. {text}. Close to the metro.")
        r = publish(ctx, owner, lid)
        a.that(r.status == 400 and "contact_details_in_text" in r.text, f"publish with {text!r}: HTTP {r.status}")
        if r.status == 400:
            a.that("Seekers reach you through Nivas" in r.text, "the refusal lacks the agreed message")
        status = dig(ctx.get(f"/properties/{lid}/manage", auth=owner).json, "status")
        a.that(status == "DRAFT", f"the draft with {text!r} is {status}")
    live = live_listing(ctx, owner, "contact-live")
    before = dig(ctx.get(f"/properties/{live}/manage", auth=owner).json, "description")
    r = ctx.request("PUT", f"/properties/{live}", auth=owner,
                    body=listing_body(ctx, "contact-live", description=f"{before} Call 98765 43210."))
    a.that(r.status == 400 and "contact_details_in_text" in r.text, f"live edit adding a phone: HTTP {r.status}")
    after = dig(ctx.get(f"/properties/{live}/manage", auth=owner).json, "description")
    a.that(after == before, "the refused edit changed the live listing")


@check("UAT-218", "duplicates and price outliers: own copy 400, reused photo flagged, outlier warning then flagged")
def _(ctx, a):
    owner = seller(ctx, "dup-owner")
    live_listing(ctx, owner, "dup-original", price=40000)
    copy = draft(ctx, owner, "dup-copy", price=40500)
    r = publish(ctx, owner, copy)
    a.that(r.status == 400 and "duplicate_own_listing" in r.text, f"same-seller copy at 40,500: HTTP {r.status}")
    if dig(ctx.get("/media/config").json, "enabled") is False:
        # DEC-99 (d): only uploaded photos are hashed (dHash); a pasted link is never compared, so the copy
        # needs uploads (MinIO) on the stack. W3-QA1-BE1-2 asks whether a reused pasted link should flag too.
        a.note("reused-photo part NOTRUN: uploads are off on this stack (GET /media/config enabled=false)")
    else:
        other = seller(ctx, "dup-other")
        photo = listing_body(ctx, "dup-original")["images"]
        reused = live_listing(ctx, other, "dup-photo", images=photo, price=52000, bedrooms=3)
        flagged = items_of(ctx.get("/admin/moderation/queue", query={"type": "AUTO_FLAGGED", "size": 100},
                                   auth="admin").json)
        a.that(any(dig(f, "listing", "id") == reused for f in flagged), "a reused photo is not in AUTO_FLAGGED")
        a.that(ctx.get(f"/properties/{reused}").status == 200, "the reused-photo listing is not live")
    comparables = [c for c in ("C1", "C2", "C3", "C4", "C5") if dig(ctx.fixtures, "fixtures", c, "id")]
    if len(comparables) < 5:
        a.note("outlier part NOTRUN: needs the C1-C5 fixtures (seed-demo.py --placement-fixtures)")
        return
    # DEC-99 (e): the outlier check runs on create (where confirmWarnings travels), not on the status change.
    warn = ctx.request("POST", "/properties", auth=owner, body=listing_body(ctx, "outlier", bedrooms=3, price=2000))
    a.that(warn.status == 422 and "publish_warning" in warn.text and "PRICE_OUTLIER" in warn.text,
           f"creating a 3 BHK at 2,000: HTTP {warn.status} {warn.text[:150]}")
    if warn.status == 201:
        ctx.made.setdefault("listings", []).append((owner, warn.json["id"]))
    cheap = draft(ctx, owner, "outlier", bedrooms=3, price=2000, confirmWarnings=["PRICE_OUTLIER"])
    ok = publish(ctx, owner, cheap)
    a.status(ok, 200, 201)
    flagged = items_of(ctx.get("/admin/moderation/queue", query={"type": "AUTO_FLAGGED", "size": 100},
                               auth="admin").json)
    a.that(any(dig(f, "listing", "id") == cheap for f in flagged), "the confirmed outlier is not flagged")


# ----------------------------------------------------------------------------- privacy and RERA (F-27, F-30)

@check("UAT-219", "private address: no addressLine and ≤ 2 dp coordinates in public reads; reveal shows it")
def _(ctx, a):
    owner = seller(ctx, "private-owner", verify=True)  # DEC-64: the reveal below must succeed
    lid = live_listing(ctx, owner, "private")
    ref = ref_of(ctx, owner, lid)
    reads = {"public detail": ctx.get(f"/properties/{lid}"), "SEO detail": ctx.get(f"/seo/listings/{ref}")}
    time.sleep(3)
    reads["search"] = ctx.get("/search", query={"city": CITY, "size": 100})
    for label, r in reads.items():
        body = r.json
        if label == "search":
            body = [h for h in items_of(body) if h.get("id") == lid]
        a.that("5th Cross" not in json.dumps(body), f"{label} carries the private address line")
        for path, value in coordinates(body):
            if ".locality." in path:
                continue  # the locality's registry centre (GET /localities), the same for every home there
            a.that(max_decimals(value) <= 2, f"{label} {path}={value} has more than 2 decimals")
    seeker, _ = verified(ctx, "revealer")
    rev = ctx.request("POST", f"/properties/{lid}/contact-reveal", auth=seeker, body={})
    a.status(rev, 200)
    a.that("5th Cross" in json.dumps(dig(rev.json, "address") or ""), "the reveal does not show the address")
    agent = seller(ctx, "public-agent", "AGENT")
    alid = live_listing(ctx, agent, "agent-public", addressVisibility="PUBLIC")
    a.that("5th Cross" in ctx.get(f"/properties/{alid}").text, "an agent listing set to Everyone hides the address")


@check("UAT-223", "agent RERA: agency and RERA on agent listings; project RERA required where configured")
def _(ctx, a):
    agent = seller(ctx, "rera-agent", "AGENT")
    # Not the whole run id: identity refuses an agency name with 10+ digits as contact details (W3-QA1-BE3-4).
    agency = f"UAT qa1 Realty {ctx.run_id.rsplit('-', 1)[-1]}"
    p = ctx.request("PATCH", "/auth/me/profile", auth=agent, body={
        "agencyName": agency, "agentReraNumber": "A51700012345", "agentReraState": "MH"})
    a.status(p, 200)
    lid = live_listing(ctx, agent, "rera-agent")
    ref = ref_of(ctx, agent, lid)
    deadline, sel = time.monotonic() + 60, {}
    while time.monotonic() < deadline and sel.get("agencyName") != agency:
        sel = dig(ctx.get(f"/seo/listings/{ref}").json, "seller") or {}
        time.sleep(0 if sel.get("agencyName") == agency else 2)
    a.that(sel.get("agencyName") == agency, f"agency on the agent listing: {sel}")
    a.that(sel.get("reraNumber") == "A51700012345" and sel.get("reraState") == "MH", f"RERA on the listing: {sel}")
    owner_ref = ref_of(ctx, seller(ctx, "rera-owner"), live_listing(ctx, seller(ctx, "rera-owner"), "rera-owner"))
    osel = dig(ctx.get(f"/seo/listings/{owner_ref}").json, "seller") or {}
    a.that(not osel.get("agencyName") and not osel.get("reraNumber"), f"an owner listing carries agent fields: {osel}")
    if "MH" not in ctx.rera_states:
        a.note("project RERA part NOTRUN: pass --rera-states MH for a stack with NIVAS_RERA_REQUIRED_STATES=MH")
        return
    mumbai = dict(listingType="SALE", price=18500000, possessionStatus="UNDER_CONSTRUCTION", city="Mumbai",
                  state="Maharashtra", pincode="400050", latitude=19.0596, longitude=72.8295)
    bad = draft(ctx, agent, "rera-project", **mumbai)
    r = publish(ctx, agent, bad)
    a.that(r.status == 400 and "project_rera_required" in r.text, f"no project RERA in MH: HTTP {r.status}")
    good = draft(ctx, agent, "rera-project-ok", reraId="P51800012345", **mumbai)
    a.status(publish(ctx, agent, good), 200)
    a.that("P51800012345" in ctx.get(f"/properties/{good}").text, "the project RERA id is not shown")


# ----------------------------------------------------------------------------- verified enquiry (F-28)

def enquiry(ctx, lid: str, phone: str, key: str | None = None, **extra):
    body = {"name": "UAT qa1 enquirer", "email": f"e2e+qa1uat-{ctx.run_id}-enq@nivas.test", "phone": phone,
            "message": f"UAT qa1-{ctx.run_id}: is it available?", **extra}
    return ctx.request("POST", f"/properties/{lid}/leads", auth=key, body=body)


def crm_lead(ctx, owner: str, lid: str) -> dict:
    leads = items_of(ctx.get(f"/properties/{lid}/leads", auth=owner).json)
    return leads[0] if leads else {}


@check("UAT-220", "verified enquiry on: otp_required, invalid_code, verified lead, token reuse, signed-in skip")
def _(ctx, a):
    if ctx.lead_otp != "on":
        raise NotRun("the stack has lead OTP off; pass --lead-otp on for a stack with NIVAS_LEAD_OTP_REQUIRED=true")
    owner = seller(ctx, "otp-owner")
    lid = live_listing(ctx, owner, "otp")
    phone = next(p for p in fake_phones(ctx) if p not in ctx._cache.setdefault("phones-used", set()))
    ctx._cache["phones-used"].add(phone)
    a.problem(enquiry(ctx, lid, phone), 400, "otp_required")
    before = sms_count(ctx, phone)
    a.status(ctx.request("POST", f"/properties/{lid}/leads/otp", body={"phone": phone}), 202)
    code = phone_code(ctx, phone, after=before)
    wrong = "000000" if code != "000000" else "111111"
    a.problem(enquiry(ctx, lid, phone, otpCode=wrong), 400, "invalid_code")
    ok = enquiry(ctx, lid, phone, otpCode=code)
    a.status(ok, 201)
    token = dig(ok.json, "verificationToken")
    a.that(bool(token), "a verified enquiry returns no verificationToken")
    a.that(dig(crm_lead(ctx, owner, lid), "phoneVerified") is True, "the CRM lead is not marked phone verified")
    second = live_listing(ctx, owner, "otp-second")
    a.status(enquiry(ctx, second, phone, verificationToken=token), 201)
    signed, sphone = verified(ctx, "otp-signed-in")
    third = live_listing(ctx, owner, "otp-third")
    a.status(enquiry(ctx, third, sphone, key=signed), 201)


@check("UAT-221", "verified enquiry off: anonymous enquiry accepted without a code, not marked verified")
def _(ctx, a):
    if ctx.lead_otp != "off":
        raise NotRun("the stack has lead OTP on; pass --lead-otp off for the default configuration")
    owner = seller(ctx, "nootp-owner")
    lid = live_listing(ctx, owner, "nootp")
    a.status(enquiry(ctx, lid, fake_phones(ctx)[-1]), 201)
    a.that(dig(crm_lead(ctx, owner, lid), "phoneVerified") is not True, "an unverified enquiry shows as verified")


# ---------------------------------------------------------------------------------- account (F-31, F-32)

@check("UAT-224", "phone-only account adds an email (Mailpit link), sets a password and signs in by email")
def _(ctx, a):
    # A number an earlier UAT-224 used signs in to that run's account, which already has an email and a password.
    # Take the next number then (at most three: OTP requests are limited per IP). The row has its own pool of 1000.
    uid = None
    for phone in [p for p in phone_only_numbers(ctx) if p not in ctx._cache.setdefault("phones-used", set())][:3]:
        ctx._cache["phones-used"].add(phone)
        before = sms_count(ctx, phone)
        r = ctx.request("POST", "/auth/otp/request", body={"phone": phone})
        otp_limit(r, "phone sign-in code")
        a.status(r, 202)
        r = ctx.request("POST", "/auth/otp/verify", body={"phone": phone, "code": phone_code(ctx, phone, after=before),
                                                         "fullName": f"UAT qa1 {ctx.run_id} phone only"})
        a.status(r, 200)
        ctx._tokens["phone-only"] = dig(r.json, "accessToken")
        mine = me(ctx, "phone-only")
        if mine.get("id") and not mine.get("hasPassword") and not mine.get("email"):
            uid = mine.get("id")
            break
    if uid is None:
        raise Stop("three fake numbers in a row belong to earlier runs' phone-only accounts; run the account cleanup")
    email = f"e2e+qa1uat-{ctx.run_id}-phoneonly@nivas.test"
    ctx.made.setdefault("accounts", []).append(email)
    a.status(ctx.request("POST", "/auth/me/email", auth="phone-only", body={"email": email}), 202)
    if ctx.email != "smtp":
        raise NotRun("email part needs --email smtp and --mailpit (the verification link)")
    token = mail_token(ctx, email, "auth.email_verify")
    a.status(ctx.request("POST", "/auth/email/verify", body={"token": token}), 200)
    a.that(dig(me(ctx, "phone-only"), "emailVerified") is True, "the email is not verified after the POST")
    password = "Qa1-" + secrets.token_urlsafe(18)
    a.status(ctx.request("POST", "/auth/me/password", auth="phone-only", body={"newPassword": password}), 204)
    login = ctx.client.request("POST", "/api/v1/auth/login", body={"email": email, "password": password})
    a.status(login, 200)
    a.that(dig(login.json, "user", "id") in (None, uid), "email sign-in is a different account")


def mail_token(ctx, to: str, template_hint: str, seconds: float = 60) -> str:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        found = stub_call(ctx.mailpit, "GET", "/api/v1/search?" + urllib.parse.urlencode(
            {"query": f'to:"{to}"', "limit": 20})) or {}
        for m in found.get("messages") or []:
            full = stub_call(ctx.mailpit, "GET", f"/api/v1/message/{m['ID']}") or {}
            text = (full.get("Text") or "") + (full.get("HTML") or "")
            match = re.search(r"[?&](?:t|token)=([A-Za-z0-9._~-]+)", text)
            if match:
                return urllib.parse.unquote(match.group(1))
        time.sleep(2)
    raise Stop(f"no {template_hint} mail with a token reached Mailpit for {to}")


@check("UAT-225", "profile, phone change by OTP, password change needs re-auth and signs out other sessions")
def _(ctx, a):
    key = account(ctx, "profile")
    email = f"e2e+qa1uat-{ctx.run_id}-profile@nivas.test"
    a.status(ctx.request("PATCH", "/auth/me/profile", auth=key, body={"fullName": f"UAT qa1 {ctx.run_id} renamed"}),
             200)
    a.that(dig(me(ctx, key), "fullName") == f"UAT qa1 {ctx.run_id} renamed", "the new name is not saved")
    verified(ctx, "profile")
    new, before = None, 0
    for candidate in fake_phones(ctx):
        if candidate in ctx._cache["phones-used"]:
            continue
        ctx._cache["phones-used"].add(candidate)
        before = sms_count(ctx, candidate)
        a.status(ctx.request("POST", "/auth/me/phone/request", auth=key, body={"phone": candidate}), 202)
        try:
            phone_code(ctx, candidate, seconds=5, after=before)
        except Stop:
            continue  # B3-W1-3: 202 but no code while another account (an earlier run's) holds the number
        new = candidate
        break
    if new is None:
        raise Stop("every fake number +91 90000 001[20-99] is held by another account; run the account cleanup")
    a.that(dig(me(ctx, key), "phone") != new, "the phone changed before the new number's code")
    a.problem(ctx.request("POST", "/auth/me/phone/verify", auth=key, body={"phone": new, "code": "000000"}), 400,
              "invalid_code")
    a.status(ctx.request("POST", "/auth/me/phone/verify", auth=key,
                         body={"phone": new, "code": phone_code(ctx, new, after=before)}), 200)
    a.problem(ctx.request("POST", "/auth/me/password", auth=key,
                          body={"newPassword": "Qa1-" + secrets.token_urlsafe(18)}), 403, "reauth_required")
    other = ctx.client.request("POST", "/api/v1/auth/login", body={"email": email, "password": ctx.password_of(key)})
    refresh = dig(other.json, "refreshToken")
    newpw = "Qa1-" + secrets.token_urlsafe(18)
    a.status(ctx.request("POST", "/auth/me/password", auth=key,
                         body={"currentPassword": ctx.password_of(key), "newPassword": newpw}), 204)
    if refresh:
        again = ctx.client.request("POST", "/api/v1/auth/refresh", body={"refreshToken": refresh})
        a.that(again.status == 401, f"another session's refresh token still works after a password change: "
               f"HTTP {again.status}")


@check("UAT-226", "delete account: re-auth, 204, listing 410, sign-in fails")
def _(ctx, a):
    key = seller(ctx, "leaving")
    email = f"e2e+qa1uat-{ctx.run_id}-leaving@nivas.test"
    lid = live_listing(ctx, key, "leaving")
    ref = ref_of(ctx, key, lid)
    a.problem(ctx.request("DELETE", "/auth/me", auth=key, body={"confirm": "DELETE"}), 403, "reauth_required")
    a.status(ctx.request("DELETE", "/auth/me", auth=key, body={"confirm": "DELETE",
                                                               "currentPassword": ctx.password_of(key)}), 204)
    gone = wait_status(ctx, f"/seo/listings/{ref}", (410,), seconds=60)
    a.that(gone.status == 410, f"the deleted seller's listing answers {gone.status}, expected 410")
    login = ctx.client.request("POST", "/api/v1/auth/login", body={"email": email,
                                                                  "password": ctx.password_of(key)})
    a.that(login.status in (401, 403), f"sign-in after deletion: HTTP {login.status}")
    ctx.made["listings"] = [(o, l) for o, l in ctx.made.get("listings", []) if l != lid]


@check("UAT-228", "notification preferences: locked categories stay on, tips off by default, a category goes off")
def _(ctx, a):
    key = account(ctx, "prefs", "OWNER")
    r = ctx.get("/notifications/preferences", auth=key)
    a.status(r, 200)
    cats = {c.get("key"): c for c in (dig(r.json, "categories") or [])}
    for locked in ("TRANSACTIONAL", "SECURITY"):
        a.that(dig(cats, locked, "locked") is True, f"{locked} is not locked")
    a.that(dig(cats, "TIPS_AND_OFFERS", "email") is False, "Tips and offers is on by default")
    changed = [dict(c, email=False) if c.get("key") in ("LISTING_UPDATES", "TRANSACTIONAL") else c
               for c in cats.values()]
    a.status(ctx.request("PUT", "/notifications/preferences", auth=key, body={"categories": changed}), 200)
    after = {c.get("key"): c for c in (dig(ctx.get("/notifications/preferences", auth=key).json, "categories") or [])}
    a.that(dig(after, "LISTING_UPDATES", "email") is False, "Listing updates email is still on")
    a.that(dig(after, "TRANSACTIONAL", "email") is not False, "a locked category was switched off")
    if ctx.email == "smtp":
        try:
            ctx.pay(Asserter(), key, "LISTING_5")
        except NotRun as e:
            a.note(f"receipt part NOTRUN: {e}")
            return
        email = f"e2e+qa1uat-{ctx.run_id}-prefs@nivas.test"
        # The receipt goes out asynchronously, and the welcome mail is not it. An account that pays the moment it
        # registers can beat notification's contact replica (nivas.user.v1): the first attempt fails "no contact
        # details yet" and the retry one minute later sends it. Allow two minutes.
        deadline, found = time.monotonic() + 120, {}
        while time.monotonic() < deadline and not found.get("messages"):
            found = stub_call(ctx.mailpit, "GET", "/api/v1/search?" + urllib.parse.urlencode(
                {"query": f'to:"{email}" subject:"Receipt"', "limit": 20})) or {}
            time.sleep(0 if found.get("messages") else 2)
        a.that(bool(found.get("messages")), "the receipt was not emailed within 120 s with Listing updates off")


@check("UAT-230", "GST: 29… CGST+SGST, 27… IGST, bad checksum 400, another user's PDF 404")
def _(ctx, a):
    for g, valid in (("29ABCDE1234F1ZW", True), ("27ABCDE1234F1Z0", True), ("29ABCDE1234F1Z5", False)):
        a.that(gstin.is_valid(g) is valid, f"the oracle disagrees with T-26 on {g}")
    key = account(ctx, "gst", "OWNER")

    def details(g: str) -> dict:
        return {"legalName": f"UAT qa1 {ctx.run_id} Properties", "gstin": g, "addressLine1": "12 Residency Road",
                "city": "Bengaluru" if g.startswith("29") else "Pune", "stateCode": gstin.state_code(g),
                "pincode": "560025" if g.startswith("29") else "411001"}
    a.problem(ctx.request("PUT", "/me/billing-details", auth=key, body=details("29ABCDE1234F1Z5")), 400,
              "invalid_gstin")
    for g, split in (("29ABCDE1234F1ZW", "intra"), ("27ABCDE1234F1Z0", "inter")):
        a.status(ctx.request("PUT", "/me/billing-details", auth=key, body=details(g)), 200)
        order = ctx.pay(Asserter(), key, "LISTING_5")
        oid = order.get("id") or order.get("orderId")
        inv = ctx.get(f"/orders/{oid}/invoice", auth=key).json or {}
        if split == "intra":
            a.that(inv.get("cgstPaise", 0) > 0 and inv.get("sgstPaise", 0) > 0 and not inv.get("igstPaise"),
                   f"{g}: expected CGST + SGST, got {inv}")
        else:
            a.that(inv.get("igstPaise", 0) > 0 and not inv.get("cgstPaise"), f"{g}: expected IGST, got {inv}")
        a.that(dig(ctx.order(key, oid), "invoice", "gstin") == g, f"{g} is not on the order's invoice")
        pdf = f"/orders/{oid}/invoice.pdf"
        as_pdf = {"Accept": "application/pdf"}  # the endpoint produces only application/pdf (406 otherwise)
        mine = ctx.get(pdf, auth=key, headers=as_pdf)
        a.that(mine.status == 200 and mine.text.startswith("%PDF"), f"the buyer cannot download the invoice PDF: "
                                                                    f"HTTP {mine.status}")
        stranger = ctx.get(pdf, auth=account(ctx, "gst-stranger", "OWNER"), headers=as_pdf)
        a.that(stranger.status == 404, f"another user's invoice PDF: HTTP {stranger.status}, expected 404")


# ------------------------------------------------------------------------------------------- seeker APIs

def search_total(ctx, **query) -> int:
    r = ctx.get("/search", query={**query, "size": 1})
    return int(dig(r.json, "results", "totalElements") or dig(r.json, "totalElements") or 0) if r.status == 200 else -1


@check("UAT-200", "relaxations: counts equal /search after removing the filter; widen = +20 %", writes=False)
def _(ctx, a):
    query = {"city": CITY, "locality": LOCALITY, "listingType": "RENT", "bedrooms": 3, "maxPrice": 20000}
    r = ctx.get("/search/relaxations", query=query)
    a.status(r, 200)
    a.cache(r, "max-age=60")
    body = r.json or {}
    a.that(body.get("total") == search_total(ctx, **query), "relaxations total differs from /search")
    offered = body.get("removeFilters") or []
    a.that({f.get("param") for f in offered} <= set(query) - {"city", "listingType"},
           f"offers a filter the search does not have: {offered}")
    for f in offered:
        rest = {k: v for k, v in query.items() if k != f.get("param")}
        a.that(f.get("count") == search_total(ctx, **rest), f"remove {f.get('param')}: count {f.get('count')} "
               "differs from /search")
    widen = body.get("widenBudget")
    if widen:
        a.that(widen.get("maxPrice") == 24000, f"widen is not +20 %: {widen}")
        a.that(widen.get("count") == search_total(ctx, **{**query, "maxPrice": widen.get("maxPrice")}),
               "widen count differs from /search")
    a.no_pii(r, "relaxations")


@check("UAT-199", "alert from a landing: city/locality criteria saved as sent and read back", writes=True)
def _(ctx, a):
    key = account(ctx, "alerts")
    # The saved criteria are the /search request (§3.15): localitySlugs and bedrooms are lists.
    criteria = {"city": CITY, "localitySlugs": [LOCALITY], "listingType": "RENT", "bedrooms": [2]}
    r = ctx.request("POST", "/saved-searches", auth=key, body={"name": f"UAT qa1-{ctx.run_id} landing alert",
                                                                "criteria": criteria, "alertFrequency": "INSTANT",
                                                                "source": "landing"})
    a.status(r, 200, 201)
    sid = dig(r.json, "id")
    ctx.made.setdefault("saved-searches", []).append((key, sid))
    saved = next((s for s in items_of(ctx.get("/saved-searches", auth=key).json) if s.get("id") == sid), {})
    for k, v in criteria.items():
        a.that(json.dumps(dig(saved, "criteria", k)).lower() == json.dumps(v).lower(), f"criteria {k} read back as "
               f"{dig(saved, 'criteria', k)}")


@check("UAT-203", "by-owner: OWNER buckets in the sitemap feed, sellerType=OWNER returns owner cards only",
       writes=False)
def _(ctx, a):
    r = ctx.get("/seo/sitemap/buckets")
    a.status(r, 200)
    buckets = dig(r.json, "buckets") or []
    a.that(any(b.get("sellerType") == "OWNER" for b in buckets), "no OWNER bucket in the sitemap feed")
    owners = ctx.get("/search", query={"city": CITY, "sellerType": "OWNER", "size": 50})
    a.status(owners, 200)
    a.that(all(h.get("sellerType") == "OWNER" for h in items_of(owners.json)), "sellerType=OWNER returns agents")
    promoted = ctx.get("/search/promoted", query={"surfaces": "SEARCH_TOP", "city": CITY, "sellerType": "OWNER"})
    if promoted.status == 200:
        cards = [c for s in (promoted.json or {}).values() if isinstance(s, list) for c in s]
        a.that(all(c.get("sellerType") == "OWNER" for c in cards), "promoted cards ignore sellerType=OWNER")


@check("UAT-209", "not-yet city: registry city 200 with no listings, unknown city 404, city-only alert",
       writes=False)
def _(ctx, a):
    a.problem(ctx.get("/home/atlantis"), 404, "city_not_found")
    empty = dig(ctx.fixtures, "emptyRegistryCity")
    if not empty:
        a.note("registry-city part NOTRUN: no emptyRegistryCity in the fixture manifest (seed-demo.py)")
    else:
        r = ctx.get(f"/home/{empty}")
        a.status(r, 200)
        city = dig(r.json, "city") or {}
        a.that(str(empty).lower() in (str(city.get("slug")).lower(), str(city.get("name")).lower()),
               f"home/{empty} does not name the city: {city}")
    if ctx.write:
        key = account(ctx, "notify")
        r = ctx.request("POST", "/saved-searches", auth=key, body={
            "name": f"UAT qa1-{ctx.run_id} notify {empty or 'mysuru'}", "criteria": {"city": empty or "mysuru"},
            "alertFrequency": "DAILY"})
        a.status(r, 200, 201)
        ctx.made.setdefault("saved-searches", []).append((key, dig(r.json, "id")))


@check("UAT-210", "trending threshold: trending only above it, else recent; crawler reads add no views",
       writes=False)
def _(ctx, a):
    r = ctx.get(f"/home/{CITY}")
    a.status(r, 200)
    # trending and recent are home sections (sections[].id), exactly one of the two (DEC-86)
    sections = {s.get("id"): s for s in (r.json or {}).get("sections") or [] if isinstance(s, dict)}
    a.that(("trending" in sections) != ("recent" in sections),
           f"expected exactly one of the sections trending and recent, got {sorted(map(str, sections))}")
    if "trending" in sections:
        a.that(len(sections["trending"].get("listings") or []) >= ctx.trending_min_listings,
               "trending shown below the listing threshold")
    hits = items_of(ctx.get("/search", query={"city": CITY, "size": 1}).json)
    if hits:
        lid = hits[0]["id"]
        before = dig(ctx.get(f"/properties/{lid}").json, "viewCount")
        for _ in range(5):
            ctx.get(f"/properties/{lid}", headers={"User-Agent": GOOGLEBOT})
        after = dig(ctx.get(f"/properties/{lid}").json, "viewCount")
        a.that(before == after, f"crawler GETs changed viewCount {before} → {after}")


# -------------------------------------------------------------------------------- DEC-64 (UAT-239)

@check("UAT-239", "unverified seller (DEC-64): reveal 403 seller_enquiries_only, no lead; enquiry works; "
       "after the seller verifies, reveal succeeds")
def _(ctx, a):
    owner = seller(ctx, "unverified-seller")
    lid = live_listing(ctx, owner, "unverified-seller")
    ref = ref_of(ctx, owner, lid)
    a.that(dig(ctx.get(f"/seo/listings/{ref}").json, "seller", "phoneVerified") is False,
           "the SEO detail does not say the seller's phone is unverified (the web hides Show phone from it)")
    seeker, phone = verified(ctx, "unverified-seller-seeker")
    refused = ctx.request("POST", f"/properties/{lid}/contact-reveal", auth=seeker, body={})
    a.problem(refused, 403, "seller_enquiries_only")
    a.that(not dig(refused.json, "phone") and not dig(refused.json, "address") and not dig(refused.json,
           "whatsappUrl"), "the refusal carries contact data")
    a.that(not crm_lead(ctx, owner, lid), "a refused reveal created a lead")
    a.status(enquiry(ctx, lid, phone, key=seeker), 201)
    # The seller verifies; the lead replica hears user.updated and reveal works without a re-publish.
    verified(ctx, "unverified-seller", "OWNER")
    deadline = time.monotonic() + 60
    while True:
        shown = ctx.request("POST", f"/properties/{lid}/contact-reveal", auth=seeker, body={})
        if shown.status == 200 or time.monotonic() > deadline:
            break
        time.sleep(3)
    a.status(shown, 200)


# -------------------------------------------------------------------------------- P2-in rows (UAT-240+)

@check("UAT-240", "enquiries only (F-46): no reveal (403), enquiries work; conquest opt-out empties the rail")
def _(ctx, a):
    owner = seller(ctx, "enquiry-only", verify=True)  # verified, so the 403 below is the F-46 choice
    lid = live_listing(ctx, owner, "enquiry-only", contactPreference="ENQUIRY_ONLY", conquestOptOut=True)
    ref = ref_of(ctx, owner, lid)
    a.that(dig(ctx.get(f"/seo/listings/{ref}").json, "contactPreference") == "ENQUIRY_ONLY",
           "SEO detail does not say enquiries only")
    seeker, phone = verified(ctx, "enquiry-only-seeker")
    a.problem(ctx.request("POST", f"/properties/{lid}/contact-reveal", auth=seeker, body={}), 403,
              "seller_enquiries_only")
    a.status(enquiry(ctx, lid, phone, key=seeker), 201)
    time.sleep(3)
    rail = ctx.get("/search/promoted", query={"surfaces": "SIMILAR_RAIL", "forListing": lid})
    a.status(rail, 200)
    a.that(not (dig(rail.json, "SIMILAR_RAIL") or dig(rail.json, "rail") or []), "an opted-out listing's similar "
           "rail has promoted cards")


@check("UAT-241", "map search (F-37): clusters when wide, pins when close, private pins ≤ 2 dp, polygon cap",
       writes=False)
def _(ctx, a):
    wide = ctx.get("/search/map", query={"city": CITY, "bbox": "77.4,12.8,77.8,13.1", "zoom": 10})
    a.status(wide, 200)
    a.cache(wide, "max-age=60")
    a.that("clusters" in (wide.json or {}), "zoom 10 does not answer clusters")
    close = ctx.get("/search/map", query={"city": CITY, "bbox": "77.60,12.92,77.65,12.95", "zoom": 14})
    a.status(close, 200)
    body = close.json or {}
    if body.get("total", 0) <= 200:
        a.that("pins" in body, "zoom 14 with ≤ 200 results does not answer pins")
    for pin in body.get("pins") or []:
        a.that(set(pin) <= {"id", "ref", "slug", "lat", "lon", "price", "bedrooms", "listingType"},
               f"a pin carries more than §3.12 allows: {sorted(pin)}")
    poly = ";".join(f"{12.9 + i * 0.001},{77.6 + (i % 2) * 0.01}" for i in range(21))
    a.problem(ctx.get("/search/map", query={"city": CITY, "bbox": "77.4,12.8,77.8,13.1", "zoom": 12,
                                            "polygon": poly}), 400, "invalid_parameter")
    a.no_pii(close, "map pins")


@check("UAT-242", "weekly seller digest (F-47): admin trigger 202, non-admin 403, no seeker data")
def _(ctx, a):
    path = "/analytics/admin/jobs/weekly-digest/run"
    a.that(ctx.request("POST", path, auth=account(ctx, "digest-seeker"), body={}).status == 403,
           "a seeker can run the weekly digest")
    first = ctx.request("POST", path, auth="admin", body={})
    a.status(first, 202)
    week = dig(first.json, "weekStart")
    a.that(dig(first.json, "job") == "weekly-digest" and isinstance(dig(first.json, "requested"), int),
           f"trigger answer {first.json} is not {{job, weekStart, requested}} (DEC-91)")
    if week:
        # DEC-91 b: one digest per seller and week, so the same week again requests nothing
        again = ctx.request("POST", path, query={"weekStart": week}, auth="admin", body={})
        a.status(again, 202)
        a.that(dig(again.json, "requested") == 0, f"re-running week {week} requested {dig(again.json, 'requested')}")
        from datetime import date, timedelta
        tuesday = (date.fromisoformat(week) + timedelta(days=1)).isoformat()
        a.status(ctx.request("POST", path, query={"weekStart": tuesday}, auth="admin", body={}), 400)
    owner = ctx._cache.get("reported", (None,))[0]
    if owner:
        n = wait_notification(ctx, owner, "seller.weekly_digest", 30)
        if n:
            a.that(not pii.pii_findings(json.dumps(n)), "the digest carries personal data")


@check("UAT-243", "compare (F-38): no seller phone or email in the payload; items carry ref and slug",
       writes=False)
def _(ctx, a):
    ids = [h["id"] for h in items_of(ctx.get("/search", query={"city": CITY, "size": 3}).json)]
    if len(ids) < 2:
        raise NotRun("fewer than 2 live listings in Bengaluru")
    r = ctx.get("/compare", query={"ids": ",".join(ids)})
    a.status(r, 200)
    a.no_pii(r, "compare")
    items = items_of(r.json) or items_of(dig(r.json, "listings")) or items_of(dig(r.json, "properties"))
    a.that(bool(items) and all(i.get("ref") and i.get("slug") for i in items), "compare items lack ref/slug")


@check("UAT-244", "price-drop alerts (F-39): 2 % drop notifies the shortlister once; 0.5 % does not")
def _(ctx, a):
    owner = seller(ctx, "price-drop")
    lid = live_listing(ctx, owner, "price-drop", price=50000)
    seeker = account(ctx, "shortlister")
    # A seeker shortlists a home they found: wait until search shows it, so this row tests price-drop alerts. A save
    # in the first second after publishing can meet RC4-QA1-BE3-1 (404 or 409 while engagement's replica catches up).
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        hits = items_of(ctx.get("/search", query={"city": CITY, "size": 100, "q": ctx.run_id}).json)
        if any(h.get("id") == lid for h in hits):
            break
        time.sleep(1)
    a.status(ctx.request("PUT", f"/shortlist/{lid}", auth=seeker, body={}), 200, 201, 204)
    time.sleep(3)
    a.status(ctx.request("PUT", f"/properties/{lid}", auth=owner, body=listing_body(ctx, "price-drop", price=49750)),
             200)
    a.that(wait_notification(ctx, seeker, "shortlist.price_drop", 20) is None, "a 0.5 % drop notified")
    a.status(ctx.request("PUT", f"/properties/{lid}", auth=owner, body=listing_body(ctx, "price-drop", price=48700)),
             200)
    a.that(wait_notification(ctx, seeker, "shortlist.price_drop", 60) is not None, "a 2 % drop did not notify")
    count = sum(1 for n in notifications(ctx, seeker) if "shortlist.price_drop" in (n.get("template") or ""))
    a.that(count == 1, f"{count} price-drop notices, expected 1")


@check("UAT-245", "WhatsApp (F-41): channel refused while disabled, opt-in stored, bad webhook signature 401")
def _(ctx, a):
    phone = fake_phones(ctx)[0]
    r = ctx.request("POST", "/auth/otp/request", body={"phone": phone, "channel": "WHATSAPP"})
    if ctx.whatsapp == "off":
        a.problem(r, 400, "channel_unavailable")
    else:
        a.status(r, 202)
    key = account(ctx, "whatsapp")
    prefs = dig(ctx.get("/notifications/preferences", auth=key).json, "categories") or []
    a.status(ctx.request("PUT", "/notifications/preferences", auth=key, body={"categories": [
        dict(c, whatsapp=True) if c.get("key") == "ALERTS" else c for c in prefs]}), 200)
    after = {c.get("key"): c for c in (dig(ctx.get("/notifications/preferences", auth=key).json, "categories") or [])}
    a.that(dig(after, "ALERTS", "whatsapp") is True, "the WhatsApp opt-in is not stored")
    hook = ctx.request("POST", "/notifications/whatsapp/webhook", body={"entry": []},
                       headers={"X-Hub-Signature-256": "sha256=" + "0" * 64})
    a.that(hook.status == 401, f"a forged WhatsApp webhook: HTTP {hook.status}")


@check("UAT-246", "commercial landings (F-44): OFFICE and SHOP buckets in the feed; search by type", writes=False)
def _(ctx, a):
    seen, after = set(), None
    for _ in range(20):
        r = ctx.get("/seo/sitemap/buckets", query={"after": after} if after else None)
        a.status(r, 200)
        seen |= {b.get("propertyType") for b in dig(r.json, "buckets") or []}
        after = dig(r.json, "after")
        if not after:
            break
    # /search filters by `propertyTypes` (a list, §3.4); a singular `propertyType` is not a search parameter.
    offices = ctx.get("/search", query={"city": "pune", "listingType": "RENT", "propertyTypes": "OFFICE", "size": 50})
    a.status(offices, 200)
    a.that(all(h.get("propertyType") == "OFFICE" for h in items_of(offices.json)), "an OFFICE search returns "
           "other types")
    if not ({"OFFICE", "SHOP"} & seen):
        a.note("no OFFICE/SHOP bucket on this stack: seed commercial fixtures to check the ≥ 3 threshold")


# ------------------------------------------------------------------------------------------- teardown

@check("teardown", "archive the run's listings and delete its saved searches", run_last=True)
def _(ctx, a):
    for owner, lid in ctx.made.get("listings", []):
        try:
            r = ctx.request("DELETE", f"/properties/{lid}", auth=owner)
        except (NotRun, Stop):
            r = None
        if r is None or r.status not in (204, 404, 410):
            ctx.made.setdefault("listings-left", []).append(lid)
    for key, sid in ctx.made.get("saved-searches", []):
        if sid:
            ctx.request("DELETE", f"/saved-searches/{sid}", auth=key)


class TrustCtx(UatCtx):
    """UatCtx plus the passwords of the run's own accounts (re-auth rows)."""

    def register_tagged(self, label: str, role: str = "SEEKER") -> str:
        key = f"tagged-{label}"
        if key in self._tokens:
            return key
        email = f"e2e+qa1uat-{self.run_id}-{label}@nivas.test"
        password = "Qa1-" + secrets.token_urlsafe(18)
        r = self.request("POST", "/auth/register", body={"email": email, "password": password, "role": role,
                                                         "fullName": f"UAT qa1 {label}", "phone": uatlib.FAKE_PHONE})
        if r.status != 201 or not dig(r.json, "accessToken"):
            raise Stop(f"could not register {email}: HTTP {r.status} {r.text[:200]}")
        self._tokens[key] = r.json["accessToken"]
        self._cache[f"password:{key}"] = password
        self.made.setdefault("accounts", []).append(email)
        return key

    def password_of(self, key: str) -> str:
        return self._cache[f"password:{key}"]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--base-url", default=os.environ.get("NIVAS_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--allow-remote", action="store_true")
    parser.add_argument("--read-only", action="store_true", help="only the seeker read rows; nothing is created")
    parser.add_argument("--fixtures", type=Path, help="seed-demo.py manifest (default $NIVAS_RUN_DIR/fixtures.json)")
    parser.add_argument("--sms-stub", default=os.environ.get("NIVAS_SMS_STUB_URL"),
                        help="SMS stub the stack sends through (phone codes), e.g. http://127.0.0.1:9119")
    parser.add_argument("--mailpit", default=os.environ.get("NIVAS_MAILPIT_URL", "http://localhost:8025"))
    parser.add_argument("--email", choices=["smtp", "off"], default="smtp" if os.environ.get(
        "NIVAS_EMAIL_PROVIDER") == "smtp" else "off")
    parser.add_argument("--lead-otp", choices=["on", "off"], default="on" if os.environ.get(
        "NIVAS_LEAD_OTP_REQUIRED") == "true" else "off")
    parser.add_argument("--rera-states", default=os.environ.get("NIVAS_RERA_REQUIRED_STATES", ""))
    parser.add_argument("--whatsapp", choices=["on", "off"], default="on" if os.environ.get(
        "NIVAS_WHATSAPP_ENABLED") == "true" else "off")
    parser.add_argument("--trending-min-listings", type=int,
                        default=int(os.environ.get("NIVAS_TRENDING_MIN_LISTINGS", "4")))
    parser.add_argument("--only")
    parser.add_argument("--junit")
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--verbose", action="store_true")
    parser.add_argument("--list", action="store_true")
    args = parser.parse_args()
    pending = runner.load_pending(PENDING_FILE)
    if args.list:
        for c in CHECKS:
            wait = runner.waiting_on(pending, c.id)
            print(f"{c.id:22} {'write' if c.writes else 'read '} {c.title}" + (f"  [waiting on {wait}]" if wait
                                                                                 else ""))
        return 0
    uatlib.target_guard(args.base_url, args.allow_remote, "scripts/uat/trust.py")
    ctx = TrustCtx(base_url=args.base_url.rstrip("/"), write=not args.read_only, run_id=uatlib.new_run_id(),
                   fixtures=uatlib.load_fixtures(args.fixtures),
                   webhook_secret=os.environ.get("NIVAS_WEBHOOK_SECRET") or uatlib.MOCK_WEBHOOK_DEV_SECRET,
                   script="uat/trust.py")
    ctx.sms_stub = (args.sms_stub or "").rstrip("/")
    ctx.mailpit = args.mailpit.rstrip("/")
    ctx.email, ctx.lead_otp, ctx.whatsapp = args.email, args.lead_otp, args.whatsapp
    ctx.rera_states = {s.strip().upper() for s in args.rera_states.split(",") if s.strip()}
    ctx.trending_min_listings = args.trending_min_listings
    checks = CHECKS
    if args.only:
        wanted = {f"uat.trust.{x.strip()}" for x in args.only.split(",")} | {"uat.trust.teardown"}
        checks = [c for c in CHECKS if c.id in wanted]
    print(f"trust UAT run {ctx.run_id} against {ctx.base_url} "
          f"({'read-only' if args.read_only else 'creates tagged accounts and listings, then tears down'})")
    try:
        results = runner.run_checks(ctx, checks, pending)
    except ConnectionError as e:
        print(f"cannot reach {ctx.base_url}: {e}", file=sys.stderr)
        return 2
    return uatlib.finish(ctx, results, args, PENDING_FILE.name, "uat-trust")


if __name__ == "__main__":
    sys.exit(main())
