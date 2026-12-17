#!/usr/bin/env python3
"""Vendor UAT (QA1-K): email through Mailpit, SMS and payments through the scripts/stubs servers, GA MP purchase,
uploads and the production guard, driven through the API of an isolated stack.

    python3 scripts/stubs/all_stubs.py &                                   # 9109 Razorpay, 9119 SMS, 9129 GA MP
    python3 scripts/uat/vendors.py --email smtp --mailpit http://localhost:8025 --artifacts out/
    python3 scripts/uat/vendors.py --email off --only UAT-173              # the default-config row
    python3 scripts/uat/vendors.py --service-jar services/monetization-service/target/monetization-service.jar \\
        --only UAT-182                                                     # production guard
    python3 scripts/uat/vendors.py --list

Configuration flags describe the stack under test (they cannot be read from outside): --email smtp|off,
--ga-mp on|off, --site-url (NIVAS_SITE_URL), --mail-from / --mail-reply-to. Rows that need another
configuration report NOTRUN with the reason. Accounts are fresh tagged ones (`e2e+qa1uat-<run>-<role>@nivas.test`,
fake phones +91 90000 001xx) recorded in the leftover manifest; listings are titled `UAT qa1-<run> …` and archived
at the end. With --artifacts the run saves every Mailpit message it read and the stubs' request logs (numbers
masked by the stubs; no secret is stored by them). Never against production; a non-local stack needs
--allow-remote. Exit codes as smoke-api.py.
"""
from __future__ import annotations

import argparse
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import uatlib  # noqa: E402
from uatlib import Asserter, LiveCheck, NotRun, Stop, UatCtx, dig, items_of, stub_call  # noqa: E402

from nivas_contract import pii, runner  # noqa: E402

PENDING_FILE = Path(__file__).resolve().parent / "vendors-pending.json"
# UAT-184's word list: no developer copy in anything a user reads.
DEVELOPER_WORDS = re.compile(r"\b(webhook|mock|provider|sandbox|stub|payload)\b", re.I)
ALLOWED_UTM = {"utm_source", "utm_medium", "utm_campaign"}
URL = re.compile(r"https?://[^\s\"'<>)]+")
CHECKS: list[LiveCheck] = []


def check(row: str, title: str, writes: bool = True, run_last: bool = False):
    def register(fn):
        CHECKS.append(LiveCheck(f"uat.vendors.{row}", f"{row} {title}", fn, section="vendors", writes=writes,
                                run_last=run_last))
        return fn
    return register


# --------------------------------------------------------------------------------------------- Mailpit

class Mailpit:
    """Reads Mailpit's API (v1): search by recipient, full message, headers."""

    def __init__(self, base: str):
        self.base = base.rstrip("/")

    def search(self, query: str) -> list[dict]:
        out = stub_call(self.base, "GET", "/api/v1/search?" + urllib.parse.urlencode({"query": query, "limit": 200}))
        return (out or {}).get("messages") or []

    def message(self, mid: str) -> dict:
        return stub_call(self.base, "GET", f"/api/v1/message/{mid}") or {}

    def headers(self, mid: str) -> dict:
        return stub_call(self.base, "GET", f"/api/v1/message/{mid}/headers") or {}

    def wait_for(self, to: str, seconds: float = 60, at_least: int = 1, subject: str | None = None) -> list[dict]:
        query = f'to:"{to}"' + (f' subject:"{subject}"' if subject else "")
        deadline = time.monotonic() + seconds
        while True:
            found = self.search(query)
            if len(found) >= at_least or time.monotonic() >= deadline:
                return found
            time.sleep(2)


def mailpit(ctx) -> Mailpit:
    if ctx.email != "smtp":
        raise NotRun("needs a stack with NIVAS_EMAIL_PROVIDER=smtp pointed at Mailpit (--email smtp)")
    return Mailpit(ctx.mailpit_url)


def read_mail(ctx, summary: dict) -> dict:
    mp = Mailpit(ctx.mailpit_url)
    full = mp.message(summary["ID"])
    full["_headers"] = mp.headers(summary["ID"])
    ctx.mails[summary["ID"]] = full
    return full


def header(mail: dict, name: str) -> str | None:
    for key, values in (mail.get("_headers") or {}).items():
        if key.lower() == name.lower():
            return values[0] if isinstance(values, list) and values else values
    return None


def links(mail: dict) -> list[str]:
    return sorted(set(URL.findall((mail.get("HTML") or "") + "\n" + (mail.get("Text") or ""))))


def address(value) -> str:
    if isinstance(value, dict):
        return (value.get("Address") or "").lower()
    if isinstance(value, list) and value:
        return address(value[0])
    return str(value or "").lower()


# -------------------------------------------------------------------------------------------- accounts

def account(ctx, label: str, role: str = "SEEKER") -> tuple[str, str]:
    """(auth key, email) of a fresh tagged account for this run."""
    key = ctx.register_tagged(label, role)
    return key, f"e2e+qa1uat-{ctx.run_id}-{label}@nivas.test"


def fake_phone(n: int) -> str:
    return f"+9190000001{n:02d}"


def owner_listing(ctx, label: str, price: int = 38000, owner_label: str = "owner") -> str:
    """A published `UAT qa1-<run>` listing under the run's tagged owner `owner_label` (bought LISTING_5 first:
    at most five live listings per owner, so a row that needs more gives its own owner_label)."""
    key = f"listing:{label}"
    if key in ctx._cache:
        return ctx._cache[key]
    owner, _ = account(ctx, owner_label, "OWNER")
    if f"owner-plan:{owner_label}" not in ctx._cache:
        ctx._cache[f"owner-plan:{owner_label}"] = ctx.pay(Asserter(), owner, "LISTING_5")
    r = ctx.request("POST", "/properties", auth=owner, body={
        "title": f"UAT qa1-{ctx.run_id} {label} 2 BHK", "description": "UAT listing, archived at the end of the run.",
        "listingType": "RENT", "propertyType": "APARTMENT", "price": price, "priceNegotiable": False,
        "bedrooms": 2, "bathrooms": 2, "balconies": 1, "furnishing": "SEMI_FURNISHED", "carpetAreaSqft": 900,
        "builtUpAreaSqft": 1100, "city": "Bengaluru", "state": "Karnataka", "pincode": "560034",
        "latitude": 12.9352, "longitude": 77.6245, "amenities": ["LIFT"],
        "images": [{"url": "https://images.unsplash.com/photo-1502672260266-1c1ef2d93688"}]})
    if r.status != 201:
        raise Stop(f"could not create listing {label}: HTTP {r.status} {r.text[:200]}")
    lid = r.json["id"]
    ctx.made.setdefault("listings", []).append(lid)
    ctx._cache.setdefault("listing-owner", {})[lid] = owner   # teardown archives it as its own owner
    ctx.request("PATCH", f"/properties/{lid}/status", auth=owner, body={"status": "PENDING_REVIEW"})
    deadline = time.monotonic() + 30
    while True:
        p = ctx.request("PATCH", f"/properties/{lid}/status", auth=owner, body={"status": "ACTIVE"})
        if p.status == 200 or time.monotonic() > deadline:
            break
        time.sleep(1)
    if p.status != 200:
        raise Stop(f"could not publish listing {label}: HTTP {p.status} {p.text[:200]}")
    ctx._cache[key] = lid
    return lid


def saved_search(ctx, auth: str, frequency: str, email: bool = True, max_price: int = 45000) -> str:
    r = ctx.request("POST", "/saved-searches", auth=auth, body={
        "name": f"UAT qa1-{ctx.run_id} {frequency.lower()} 2 BHK rent Bengaluru",
        # The criteria are the /search request (§3.15): bedrooms is a list.
        "criteria": {"city": "bengaluru", "listingType": "RENT", "bedrooms": [2], "maxPrice": max_price},
        "alertFrequency": frequency, "channels": {"email": email, "inApp": True}})
    if r.status not in (200, 201):
        raise Stop(f"could not create a {frequency} saved search: HTTP {r.status} {r.text[:200]}")
    sid = r.json.get("id")
    ctx.made.setdefault("saved-searches", []).append((auth, sid))
    return sid


# --------------------------------------------------------------------------------------------- email

@check("UAT-172", "SMTP: password reset, new lead, receipt and alert arrive complete; List-Unsubscribe on alerts")
def _(ctx, a):
    mp = mailpit(ctx)
    seeker, seeker_email = account(ctx, "seeker")
    owner, owner_email = account(ctx, "owner", "OWNER")
    a.status(ctx.request("POST", "/auth/password/forgot", body={"email": seeker_email}), 202)
    owner_listing(ctx, "alerted", price=60000)  # buys the receipt-producing plan first
    lid = ctx._cache["listing:alerted"]
    lead = ctx.request("POST", f"/properties/{lid}/leads", auth=seeker, body={
        "name": "UAT qa1 seeker", "email": seeker_email, "phone": fake_phone(1),  # email is required (LeadDtos)
        "message": f"UAT qa1-{ctx.run_id} is it available?"})
    a.that(lead.status in (200, 201, 202), f"enquiry: HTTP {lead.status} {lead.text[:150]}")
    saved_search(ctx, seeker, "INSTANT")
    owner_listing(ctx, "matching", price=39000)
    seeker_mail = mp.wait_for(seeker_email, at_least=2)          # reset + alert
    # The alert follows the listing through Kafka; it can come after the reset, welcome and enquiry mails.
    alert = mp.wait_for(seeker_email, subject=f"UAT qa1-{ctx.run_id} instant")
    seeker_mail += [m for m in alert if m.get("ID") not in {s.get("ID") for s in seeker_mail}]
    a.that(bool(alert), "no saved-search alert reached the seeker in 60 s")
    owner_mail = mp.wait_for(owner_email, at_least=2)            # receipt + new lead (+ welcome, listing live)
    a.that(len(seeker_mail) >= 2, f"seeker received {len(seeker_mail)} mails in 60 s; expected the reset and the "
                                  f"alert")
    a.that(len(owner_mail) >= 2, f"owner received {len(owner_mail)} mails in 60 s; expected the receipt and the lead")
    for summary in seeker_mail + owner_mail:
        mail = read_mail(ctx, summary)
        subject = mail.get("Subject", "")
        a.that(bool(mail.get("HTML")) and bool(mail.get("Text")), f"'{subject}' is not HTML plus plain text")
        sender = address(mail.get("From"))
        a.that(sender == ctx.mail_from.lower() if ctx.mail_from else bool(sender),
               f"'{subject}' From {sender}, expected {ctx.mail_from or 'a sender'}")
        if ctx.mail_reply_to:
            a.that(address(mail.get("ReplyTo")) == ctx.mail_reply_to.lower(),
                   f"'{subject}' Reply-To {address(mail.get('ReplyTo'))}, expected {ctx.mail_reply_to}")
        a.that(bool(header(mail, "Message-ID")), f"'{subject}' has no Message-ID")
        text = (mail.get("Text") or "").lower()
        a.that("grievance" in text, f"'{subject}' footer has no grievance link")
        site = [u for u in links(mail) if ctx.site_url and u.startswith(ctx.site_url)]
        a.that(bool(site), f"'{subject}' has no link on {ctx.site_url}")
        # The saved-search alert only (its subject names the run's search); welcome and enquiry mails are not alerts.
        is_alert = summary in seeker_mail and f"UAT qa1-{ctx.run_id} instant" in subject
        has_unsub = bool(header(mail, "List-Unsubscribe")) and bool(header(mail, "List-Unsubscribe-Post"))
        if is_alert:
            a.that(has_unsub, f"alert '{subject}' lacks List-Unsubscribe / List-Unsubscribe-Post")
            ctx._cache["alert-mail"] = mail
        elif "password" in subject.lower() or "receipt" in subject.lower() or "payment" in subject.lower():
            a.that(not header(mail, "List-Unsubscribe"), f"'{subject}' carries List-Unsubscribe (alerts only)")


@check("UAT-173", "email off by default: nothing reaches Mailpit; readiness says disabled; no SMTP secret")
def _(ctx, a):
    if ctx.email != "off":
        raise NotRun("needs the default configuration (NIVAS_EMAIL_PROVIDER unset): run with --email off")
    _, email = account(ctx, "quiet")
    a.status(ctx.request("POST", "/auth/password/forgot", body={"email": email}), 202)
    time.sleep(10)
    found = Mailpit(ctx.mailpit_url).search(f'to:"{email}"') if ctx.mailpit_url else []
    a.that(not found, f"{len(found)} mail(s) reached Mailpit with email off")
    if not ctx.notification_url:
        a.note("readiness and /actuator/env not read: pass --notification-url (the service's private port)")
        return
    ready = ctx.client.request("GET", f"{ctx.notification_url}/actuator/health/readiness")
    a.that("disabled" in ready.text.lower(), f"readiness does not say email disabled: {ready.text[:200]}")
    env = ctx.client.request("GET", f"{ctx.notification_url}/actuator/env")
    if env.status == 200:
        leaks = re.findall(r'"(spring\.mail\.password|NIVAS_SMTP_PASSWORD)"[^}]*"value"\s*:\s*"([^"*]+)"', env.text)
        a.that(not leaks, f"/actuator/env shows an unmasked SMTP password ({[k for k, _ in leaks]})")


@check("UAT-196", "instant alert: ≤ 6 homes, UTMs only, no phone, no email or user id in any URL")
def _(ctx, a):
    mail = ctx._cache.get("alert-mail")
    if not mail:
        raise NotRun("needs the alert received in UAT-172")
    text = (mail.get("Text") or "") + (mail.get("HTML") or "")
    a.that(not pii.pii_findings(mail.get("Text") or ""), "the alert carries a phone number or an email address")
    homes = len(re.findall(r"/properties/[a-z0-9-]+", mail.get("Text") or ""))
    a.that(0 < homes <= 6 * 2, f"{homes} listing links in the alert (≤ 6 homes)")
    for u in links(mail):
        q = urllib.parse.parse_qs(urllib.parse.urlparse(u).query)
        a.that(not [k for k in q if k.startswith("utm_") and k not in ALLOWED_UTM], f"{u}: extra utm parameters")
        a.that("@" not in urllib.parse.unquote(u), f"{u}: an email address in a URL")
        a.that(not re.search(r"(user|uid|userId)=", u), f"{u}: a user id in a URL")
    a.that("manage alerts" in text.lower(), "no 'Manage alerts' link")


@check("UAT-198", "one-click unsubscribe turns the search off; a tampered token is refused")
def _(ctx, a):
    mail = ctx._cache.get("alert-mail")
    if not mail:
        raise NotRun("needs the alert received in UAT-172")
    raw = header(mail, "List-Unsubscribe") or ""
    https = [u.strip("<> ") for u in raw.split(",") if "http" in u]
    a.that(bool(https), f"List-Unsubscribe has no https URL: {raw[:200]}")
    if not https:
        return
    url = urllib.parse.urlparse(https[0])
    token = (urllib.parse.parse_qs(url.query).get("t") or [""])[0]
    one_click = ctx.client.request("POST", "/api/v1/saved-searches/unsubscribe/one-click", query={"t": token},
                                   form={"List-Unsubscribe": "One-Click"})
    a.that(one_click.status in (200, 204), f"one-click POST: HTTP {one_click.status}")
    seeker = "tagged-seeker"
    listed = ctx.get("/saved-searches", auth=seeker)
    rows = listed.json if isinstance(listed.json, list) else dig(listed.json, "content") or []
    a.that(any(r.get("alertFrequency") == "OFF" for r in rows if isinstance(r, dict)),
           "no saved search is OFF after the one-click unsubscribe")
    tampered = token[:-2] + ("AA" if not token.endswith("AA") else "BB")
    bad = ctx.request("POST", "/saved-searches/unsubscribe", body={"token": tampered, "scope": "SEARCH"})
    a.problem(bad, 400, "invalid_token")


@check("UAT-197", "digests: DAILY lists both matches once; OFF and email-off send no email")
def _(ctx, a):
    mp = mailpit(ctx)
    daily, daily_email = account(ctx, "daily")
    off, off_email = account(ctx, "off")
    saved_search(ctx, daily, "DAILY", max_price=30000)
    saved_search(ctx, off, "OFF", max_price=30000)
    ids = {owner_listing(ctx, "digest-a", price=28000), owner_listing(ctx, "digest-b", price=29000)}
    # The digest is built from search; a run straight after publishing can miss listings not yet indexed.
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        found = ctx.get("/search", query={"city": "bengaluru", "listingType": "RENT", "maxPrice": 30000, "size": 100})
        if ids <= {h.get("id") for h in items_of(found.json)}:
            break
        time.sleep(1)
    else:
        raise Stop("the two digest listings are not searchable after 30 s")
    r = ctx.request("POST", "/admin/alerts/run", query={"frequency": "DAILY"}, auth="admin")  # T-15
    if r.status == 404:
        raise Stop("POST /admin/alerts/run is not on this stack (BE3-10)")
    a.that(r.status in (200, 202, 204), f"POST /admin/alerts/run: HTTP {r.status}")
    name = f"UAT qa1-{ctx.run_id} "   # the saved-search name; the account's welcome mail is not a digest
    got = mp.wait_for(daily_email, seconds=60, subject=name + "daily")
    a.that(len(got) == 1, f"DAILY subscriber received {len(got)} digests; expected one")
    if got:
        mail = read_mail(ctx, got[0])
        body = mail.get("Text") or ""
        # The mail shows a generated title ("2 BHK Apartment for rent in …"), not the owner's: match by ref.
        owner, _ = account(ctx, "owner", "OWNER")
        refs = [dig(ctx.get(f"/properties/{lid}/manage", auth=owner).json, "ref") for lid in sorted(ids)]
        listed = [ref for ref in refs if ref and body.count(f"/properties/{ref}?") == 1]
        a.that(len(listed) == 2, f"the digest lists {len(listed)} of the two matches once (refs {refs})")
    a.that(not mp.search(f'to:"{off_email}" subject:"{name}off"'), "the OFF subscriber received an alert email")


@check("UAT-227", "lifecycle mail renders with site links, UTMs only and no developer copy (F-32)")
def _(ctx, a):
    mailpit(ctx)
    if not ctx.mails:
        raise NotRun("needs the mail read by the earlier rows")
    for mail in ctx.mails.values():
        subject = mail.get("Subject", "")
        visible = (mail.get("Text") or "") + " " + subject
        words = sorted(set(m.lower() for m in DEVELOPER_WORDS.findall(visible)))
        a.that(not words, f"'{subject}' shows developer words {words} (UAT-184 list)")
        for u in links(mail):
            if ctx.site_url and u.startswith(ctx.site_url):
                q = urllib.parse.parse_qs(urllib.parse.urlparse(u).query)
                a.that(not [k for k in q if k.startswith("utm_") and k not in ALLOWED_UTM], f"{u}: extra UTMs")
    a.note("expiring / plan-expiring / quota / boost-ended mails need backdated fixtures (no backdating API; "
           "seed-demo.py --lifecycle-jobs runs the triggers) — manual with the real clock once")


@check("UAT-229", "no seeker phone in any mail except the seller's new-lead alert", run_last=True)
def _(ctx, a):
    mailpit(ctx)
    if not ctx.mails:
        raise NotRun("no mail was read in this run")
    owner_email = f"e2e+qa1uat-{ctx.run_id}-owner@nivas.test"
    for mail in ctx.mails.values():
        found = pii.pii_findings(mail.get("Text") or "") + pii.pii_findings(mail.get("HTML") or "")
        phones = [f for f in found if "phone" in f.lower()]
        to_owner = address(mail.get("To")) == owner_email
        lead_alert = to_owner and re.search(r"enquir|lead", mail.get("Subject", ""), re.I)
        a.that(not phones or bool(lead_alert), f"'{mail.get('Subject')}' to {address(mail.get('To'))} carries a "
                                               f"phone number")


# ---------------------------------------------------------------------------------------------- SMS

def otp_request(ctx, phone: str):
    return ctx.request("POST", "/auth/otp/request", body={"phone": phone, "purpose": "SIGN_IN", "channel": "SMS"})


def otp_limit(r) -> None:
    """10 code requests an hour per IP (identity, §3.7) shared by every row of one runner: a 429 rate_limited is the
    environment, not the product, so the row is not run."""
    if r.status == 429 and dig(r.json, "code") == "rate_limited":
        raise NotRun(f"this runner's code-request allowance (10 an hour per IP) is spent; rerun the row with --only "
                     f"after {r.headers.get('Retry-After') or dig(r.json, 'detail') or '?'}")


@check("UAT-175", "SMS through the provider: sender id, DLT entity and template ids, pinned text with the code")
def _(ctx, a):
    stub_call(ctx.sms_stub, "POST", "/__mode", {"mode": "ok"})
    phone = fake_phone(10)
    query = "/__requests?" + urllib.parse.urlencode({"to": phone})
    before = len(stub_call(ctx.sms_stub, "GET", query) or [])   # the stub keeps earlier runs' messages
    r = otp_request(ctx, phone)
    otp_limit(r)
    a.status(r, 200, 202)
    got = (stub_call(ctx.sms_stub, "GET", query) or [])[before:]
    a.that(len(got) == 1, f"the stub received {len(got)} new messages for the number; expected 1")
    if got:
        m = got[-1]
        a.that(bool(m.get("from")) and bool(m.get("dltEntityId")) and bool(m.get("dltTemplateId")),
               f"message lacks sender/DLT ids: from={m.get('from')} entity={m.get('dltEntityId')} "
               f"template={m.get('dltTemplateId')}")
        a.that(bool(re.search(r"\b\d{6}\b", m.get("body") or "")), "the text carries no 6-digit code")
        a.that(bool(m.get("authUser")), "the provider call carried no credentials")
    a.no_pii(r, "OTP response")


@check("UAT-176", "SMS failure is honest: 503 sms_unavailable, rate limit not consumed")
def _(ctx, a):
    phone = fake_phone(11)
    try:
        stub_call(ctx.sms_stub, "POST", "/__mode", {"mode": "5xx"})
        r = otp_request(ctx, phone)
        otp_limit(r)
        a.problem(r, 503, "sms_unavailable")
        stub_call(ctx.sms_stub, "POST", "/__mode", {"mode": "unknown_template"})
        r = otp_request(ctx, fake_phone(12))
        otp_limit(r)
        a.problem(r, 503, "sms_unavailable")
    finally:
        stub_call(ctx.sms_stub, "POST", "/__mode", {"mode": "ok"})
    again = otp_request(ctx, phone)
    a.that(again.status in (200, 202), f"after the outage the same number gets a code: HTTP {again.status} "
                                       f"(the failed sends must not consume the rate limit)")


# -------------------------------------------------------------------------------------------- payments

def need_razorpay(order: dict) -> None:
    if (order.get("gateway") or {}).get("name") != "razorpay":
        raise NotRun("the stack uses the mock gateway; these rows need nivas.payments.gateway=razorpay against "
                     "scripts/stubs/razorpay_stub.py")


@check("UAT-179", "gateway: valid capture pays once (replay ignored); bad signature and wrong amount do not")
def _(ctx, a):
    owner, _ = account(ctx, "buyer", "OWNER")
    order = ctx.checkout(owner, "LISTING_5")
    need_razorpay(order)
    out = ctx._pay_with_stub(order["gateway"]["gatewayOrderId"], webhook={"replay": True})
    statuses = [w.get("status") for w in out.get("webhooks") or []]
    a.that(len(statuses) == 2 and all(s in (200, 202, 204) for s in statuses), f"webhook deliveries {statuses}")
    paid = ctx.wait_order(owner, order["orderId"], ("PAID",))
    a.that(paid.get("status") == "PAID", f"order {paid.get('status')} after a valid capture")
    ent = ctx.get("/me/entitlements", auth=owner).json or {}
    a.that(ent.get("packageCode") == "LISTING_5", f"entitlement {ent.get('packageCode')} after paying LISTING_5")
    ctx._cache["paid-order"] = order["orderId"]
    bad = ctx.checkout(owner, "LISTING_25")
    out = ctx._pay_with_stub(bad["gateway"]["gatewayOrderId"], webhook={"badSignature": True})
    a.that([w.get("status") for w in out.get("webhooks") or []] == [401], f"bad signature: deliveries "
                                                                          f"{out.get('webhooks')}; expected [401]")
    a.that(ctx.wait_order(owner, bad["orderId"], ("PAID",), seconds=5).get("status") != "PAID",
           "a wrongly signed capture paid the order")
    short = ctx.checkout(owner, "LISTING_25")
    ctx._pay_with_stub(short["gateway"]["gatewayOrderId"], webhook={"amountMismatch": True})
    a.that(ctx.wait_order(owner, short["orderId"], ("PAID",), seconds=5).get("status") != "PAID",
           "a capture 100 paise short paid the order")
    ent = ctx.get("/me/entitlements", auth=owner).json or {}
    a.that(ent.get("packageCode") == "LISTING_5", f"entitlement changed to {ent.get('packageCode')} by a refused "
                                                  f"webhook")


@check("UAT-180", "pending order: expires, retry makes a new gateway order, cancel frees it")
def _(ctx, a):
    owner, _ = account(ctx, "buyer", "OWNER")
    order = ctx.checkout(owner, "LISTING_5")
    need_razorpay(order)
    job = ctx.request("POST", "/admin/billing/jobs/order-expiry/run", auth="admin")
    if job.status == 404:
        raise Stop("the order-expiry trigger is not on this stack (BE2-19)")
    expired = ctx.wait_order(owner, order["orderId"], ("EXPIRED",), seconds=max(20, ctx.order_ttl + 10))
    a.that(expired.get("status") == "EXPIRED", f"order {expired.get('status')} after the TTL "
                                               f"(NIVAS_ORDER_PENDING_TTL={ctx.order_ttl}s) and the expiry job")
    retry = ctx.request("POST", f"/orders/{order['orderId']}/retry", auth=owner)
    a.status(retry, 201)
    if retry.status == 201:
        ctx.made.setdefault("orders", []).append(dig(retry.json, "orderId"))
        a.that(dig(retry.json, "gateway", "gatewayOrderId") != order["gateway"]["gatewayOrderId"],
               "retry reused the old gateway order")
    other = ctx.checkout(owner, "LISTING_25")
    cancel = ctx.request("POST", f"/orders/{other['orderId']}/cancel", auth=owner)
    a.status(cancel, 200)
    a.that(dig(cancel.json, "status") == "CANCELLED", f"cancel returned {dig(cancel.json, 'status')}")


@check("UAT-181", "refund on non-delivery: a late capture for a lost slot is refused and fully refunded")
def _(ctx, a):
    package = ctx.refund_package
    listed = ctx.get("/packages").json or []
    if package not in {p.get("code") for p in listed if isinstance(p, dict)}:
        raise NotRun(f"{package} is not on sale on this stack (set --refund-package to a single-slot boost)")
    # Its own owner: the run's main owner already has five live listings from the email rows (LISTING_5).
    owner, _ = account(ctx, "refund-owner", "OWNER")
    first = owner_listing(ctx, "refund-a", owner_label="refund-owner")
    second = owner_listing(ctx, "refund-b", owner_label="refund-owner")
    lost = ctx.checkout(owner, package, first)
    need_razorpay(lost)
    ctx.request("POST", f"/orders/{lost['orderId']}/cancel", auth=owner)   # frees the held slot
    won = ctx.pay(Asserter(), owner, package, second)
    ctx.made.setdefault("placements", []).extend(p.get("placementId") for p in won.get("placements") or [])
    out = ctx._pay_with_stub(lost["gateway"]["gatewayOrderId"])          # the late capture
    refunded = ctx.wait_order(owner, lost["orderId"], ("REFUNDED",))
    a.that(refunded.get("status") == "REFUNDED", f"late capture left the order {refunded.get('status')}")
    a.that(not refunded.get("placements") or all(p.get("status") != "LIVE" for p in refunded["placements"]),
           "the refunded order booked a placement")
    pay_id = dig(out, "payment", "id")
    calls = [r for r in stub_call(ctx.razorpay_stub, "GET", "/__requests") or []
             if r.get("path") == f"/v1/payments/{pay_id}/refund"]
    a.that(len(calls) == 1, f"{len(calls)} refund calls for {pay_id}; expected one")
    if calls:
        amount = dig(calls[0], "body", "amount")
        a.that(amount in (None, dig(out, "payment", "amount")), f"refund amount {amount} is not the full capture")


@check("UAT-235", "GA MP purchase: one event with the order id when on; nothing when off")
def _(ctx, a):
    order_id = ctx._cache.get("paid-order")
    if not order_id:
        raise NotRun("needs the order paid in UAT-179")
    def mine_now():
        events = stub_call(ctx.ga_stub, "GET", "/__events?name=purchase") or []
        return [e for e in events if str(dig(e, "params", "transaction_id")) == str(order_id)]

    # DEC-89 b: the purchase is queued at PAID and posted by a 10 s poller
    deadline = time.monotonic() + (30 if ctx.ga_mp == "on" else 15)
    mine = mine_now()
    while not mine and time.monotonic() < deadline:
        time.sleep(2)
        mine = mine_now()
    if ctx.ga_mp == "on":
        a.that(len(mine) == 1, f"{len(mine)} purchase events for order {order_id}; expected exactly one")
        if mine:
            a.that(mine[0].get("valid") is not False, f"the purchase event is invalid: "
                                                      f"{mine[0].get('validationMessages')}")
            a.that(not pii.pii_findings(mine[0]), "the purchase event carries personal data")
            # DEC-89 a: the GA client id sent with the checkout, nothing else about the buyer
            a.that(mine[0].get("clientId") == ctx.ga_client_id,
                   f"the purchase event's client_id {mine[0].get('clientId')!r} is not the checkout's gaClientId")
    else:
        a.that(not mine, f"GA MP is off but {len(mine)} purchase events were sent for order {order_id}")


# --------------------------------------------------------------------------------------------- media

@check("UAT-187", "presigned upload: expires in ≤ 10 min; another key and an oversized PUT are refused")
def _(ctx, a):
    config = ctx.get("/media/config")
    if config.status != 200 or not dig(config.json, "enabled"):
        raise NotRun("uploads are disabled on this stack (NIVAS_MEDIA_UPLOADS_ENABLED); UAT-188 covers that mode")
    owner, _ = account(ctx, "owner", "OWNER")
    r = ctx.request("POST", "/media/uploads", auth=owner, body={"contentType": "image/jpeg", "sizeBytes": 2048})
    a.status(r, 201)
    if r.status != 201:
        return
    expires = dig(r.json, "expiresAt")
    left = (datetime.fromisoformat(expires.replace("Z", "+00:00")) - datetime.now(timezone.utc)).total_seconds()
    a.that(0 < left <= 600, f"the presigned URL lives {left:.0f} s (≤ 600)")
    url = dig(r.json, "upload", "url")
    hdrs = dig(r.json, "upload", "headers") or {}
    big = _raw_put(url, b"\xff\xd8" + b"0" * 4094, hdrs)  # declared 2048 bytes
    a.that(big >= 400, f"a PUT bigger than declared answered {big}")
    parsed = urllib.parse.urlparse(url)
    other = parsed._replace(path=parsed.path.rsplit("/", 1)[0] + "/someone-else.jpg").geturl()
    a.that(_raw_put(other, b"\xff\xd8" + b"0" * 2046, hdrs) >= 400, "a PUT to another key was accepted")
    a.note("orphan deletion needs the orphan TTL to pass (T-12): MediaContractIT covers it")


def _raw_put(url: str, data: bytes, headers: dict) -> int:
    request = urllib.request.Request(url, data=data, method="PUT", headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code
    except (urllib.error.URLError, OSError):
        return 599


# ------------------------------------------------------------------------------------- production guard

def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@check("UAT-182", "production refuses mock vendors: the service exits ≠ 0 with a clear message", writes=False)
def _(ctx, a):
    if not ctx.service_jar:
        raise NotRun("pass --service-jar (a built monetization-service jar) to start it with NIVAS_ENV=production")
    java = shutil.which("java")
    if not java:
        raise NotRun("no java on PATH (source scripts/env.sh)")
    env = {k: v for k, v in os.environ.items() if not k.startswith(("NIVAS_", "SPRING_"))}
    env.update(NIVAS_ENV="production", SPRING_PROFILES_ACTIVE="production", NIVAS_PAYMENTS_GATEWAY="mock",
               SERVER_PORT=str(free_port()), MANAGEMENT_SERVER_PORT=str(free_port()))
    proc = subprocess.Popen([java, "-jar", str(ctx.service_jar)], env=env, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    try:
        out, _ = proc.communicate(timeout=120)
    except subprocess.TimeoutExpired:
        proc.kill()  # only the process this row started
        out, _ = proc.communicate()
        a.fail("the service was still running after 120 s with mock vendors in production")
        return
    if ctx.artifacts:
        (ctx.artifacts / "uat-182-startup.log").write_text(out)
    a.that(proc.returncode != 0, "the service started with NIVAS_ENV=production and the mock gateway")
    a.that(bool(re.search(r"production", out, re.I) and re.search(r"mock", out, re.I)),
           "the failure does not say that the mock gateway is refused in production (maybe it failed for "
           "another reason, e.g. no database)")
    a.that("dev-only" not in out, "the startup output prints a dev secret")


# ------------------------------------------------------------------------------------------- teardown

@check("teardown", "archive the run's listings, cancel its placements, save artefacts", run_last=True)
def _(ctx, a):
    for pid in [p for p in ctx.made.get("placements", []) if p]:
        try:
            ctx.request("POST", f"/admin/placements/{pid}/cancel", auth="admin",
                        body={"reason": f"UAT qa1-{ctx.run_id} teardown"})
        except NotRun as e:
            a.note(f"placement {pid} not cancelled: {e}")
    owners = ctx._cache.get("listing-owner", {})
    for lid in ctx.made.get("listings", []):
        r = ctx.request("DELETE", f"/properties/{lid}", auth=owners.get(lid, "tagged-owner"))
        if r.status not in (204, 404):
            ctx.made.setdefault("listings-left", []).append(lid)
    for auth, sid in ctx.made.get("saved-searches", []):
        ctx.request("DELETE", f"/saved-searches/{sid}", auth=auth)
    if ctx.artifacts:
        ctx.artifacts.mkdir(parents=True, exist_ok=True)
        (ctx.artifacts / "mailpit-messages.json").write_text(json.dumps(list(ctx.mails.values()), indent=1))
        for name, base in (("razorpay", ctx.razorpay_stub), ("sms", ctx.sms_stub), ("ga-mp", ctx.ga_stub)):
            try:
                (ctx.artifacts / f"stub-{name}-requests.json").write_text(
                    json.dumps(stub_call(base, "GET", "/__requests"), indent=1))
            except (NotRun, Stop):
                pass
        a.note(f"artefacts in {ctx.artifacts}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--base-url", default=os.environ.get("NIVAS_BASE_URL", "http://localhost:8080"))
    parser.add_argument("--allow-remote", action="store_true")
    parser.add_argument("--email", choices=["smtp", "off"], default="smtp" if os.environ.get(
        "NIVAS_EMAIL_PROVIDER") == "smtp" else "off", help="the stack's email configuration")
    parser.add_argument("--mailpit", default=os.environ.get("NIVAS_MAILPIT_URL", "http://localhost:8025"))
    parser.add_argument("--site-url", default=os.environ.get("NIVAS_SITE_URL", "http://localhost:3000"))
    parser.add_argument("--mail-from", default=os.environ.get("NIVAS_MAIL_FROM"))
    parser.add_argument("--mail-reply-to", default=os.environ.get("NIVAS_MAIL_REPLY_TO"))
    parser.add_argument("--notification-url", help="notification-service's own port, for readiness and env")
    parser.add_argument("--razorpay-stub", default="http://127.0.0.1:9109")
    parser.add_argument("--sms-stub", default="http://127.0.0.1:9119")
    parser.add_argument("--ga-stub", default="http://127.0.0.1:9129")
    parser.add_argument("--ga-mp", choices=["on", "off"], default="on" if os.environ.get(
        "NIVAS_GA_MP_ENABLED") == "true" else "off")
    parser.add_argument("--order-ttl", type=int, default=int(os.environ.get("NIVAS_ORDER_PENDING_TTL_SECONDS", "60")),
                        help="the stack's pending-order TTL in seconds (set it short for UAT-180)")
    parser.add_argument("--refund-package", default="SEARCH_SPOTLIGHT")
    parser.add_argument("--service-jar", type=Path)
    parser.add_argument("--artifacts", type=Path)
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
            print(f"{c.id:24} {c.title}" + (f"  [waiting on {wait}]" if wait else ""))
        return 0
    uatlib.target_guard(args.base_url, args.allow_remote, "scripts/uat/vendors.py")
    ctx = UatCtx(base_url=args.base_url.rstrip("/"), write=True, run_id=uatlib.new_run_id(),
                 webhook_secret=os.environ.get("NIVAS_WEBHOOK_SECRET") or uatlib.MOCK_WEBHOOK_DEV_SECRET,
                 razorpay_stub=args.razorpay_stub.rstrip("/"), script="uat/vendors.py")
    for name in ("email", "site_url", "mail_from", "mail_reply_to", "notification_url", "sms_stub", "ga_stub",
                 "ga_mp", "order_ttl", "refund_package", "service_jar", "artifacts"):
        setattr(ctx, name, getattr(args, name))
    ctx.mailpit_url = args.mailpit.rstrip("/")
    ctx.site_url = (args.site_url or "").rstrip("/")
    ctx.mails = {}
    checks = CHECKS
    if args.only:
        wanted = {f"uat.vendors.{x.strip()}" for x in args.only.split(",")} | {"uat.vendors.teardown"}
        checks = [c for c in CHECKS if c.id in wanted]
    print(f"vendor UAT run {ctx.run_id} against {ctx.base_url} (email {args.email}, GA MP {args.ga_mp})")
    try:
        results = runner.run_checks(ctx, checks, pending)
    except ConnectionError as e:
        print(f"cannot reach {ctx.base_url}: {e}", file=sys.stderr)
        return 2
    return uatlib.finish(ctx, results, args, PENDING_FILE.name, "uat-vendors")


if __name__ == "__main__":
    sys.exit(main())
