#!/usr/bin/env python3
"""Find (and, once approved, remove) test data on a shared Nivas stack through supported API paths (QA1-C).

Dry run by default: only GET requests, nothing changes. It lists

* live listings whose title matches the test patterns (test-strategy §3.3) or whose city is not a launch city,
  walking every page of GET /search;
* what earlier automated runs recorded as not cleaned (accounts they could not delete, orders, listings), from the
  leftover manifest that scripts/smoke-api.py --write appends to ($NIVAS_RUN_DIR/test-data-left.jsonl, else
  <tmp>/nivas-run/test-data-left.jsonl);
* the account e-mail patterns that the ops step must handle (identity has no list API).

--apply archives the listed listings as ADMIN (DELETE /properties/{id}?reason=TEST_DATA, the domain path, so the
ListingSnapshot events clear search and the other replicas, and BE2-04 releases their placements) and cancels the
recorded PENDING orders. It needs --approved "<who, when>" (DEC-07: the tech director approves, once, at the start
of the release-candidate cycle), ADMIN credentials in NIVAS_CONTRACT_ADMIN_EMAIL/_PASSWORD, --allow-remote for a
non-local stack, and it never runs against $NIVAS_PROD_HOST. Accounts are deactivated by the ops step in
docs/runbooks/test-data-cleanup.md until BE3-04's admin deactivation is on the stack.

    python3 scripts/cleanup-test-data.py                       # dry run against http://localhost:8080
    python3 scripts/cleanup-test-data.py --json plan.json      # also write the plan as JSON
"""
from __future__ import annotations

import argparse
import json
import os
import re
import sys
import tempfile
import time
import urllib.parse
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "contract"))
from nivas_contract import runner  # noqa: E402
from nivas_contract.runner import NotRun  # noqa: E402

TITLE = re.compile(r"^(QA |QA$|E2E |UAT|Webfix|Maximizer QA|Alert QA|qa1-)", re.IGNORECASE)
TEST_CITY = re.compile(r"^(qatown|qacity|qaother)", re.IGNORECASE)
ACCOUNT_PATTERNS = [
    "e2e+*@nivas.test (automated runs, incl. e2e+qa1-*)",
    "qa*@example.com", "webfix*@example.com", "qaweb*@example.com", "uat*@example.com", "pm*@example.com",
    "adm*@ex.com", "seller-*@nivas.demo (old demo-billing residue)", "phone-only accounts created by QA runs",
]
KEEP_ACCOUNTS = ["owner@nivas.demo", "agent@nivas.demo", "seeker@nivas.demo"]
MAX_PAGES = 30


def manifest_path() -> Path:
    base = os.environ.get("NIVAS_RUN_DIR") or str(Path(tempfile.gettempdir()) / "nivas-run")
    return Path(base) / "test-data-left.jsonl"


def launch_cities(ctx: runner.Ctx) -> tuple[set[str], str]:
    """Canonical launch city names and slugs, lower-cased, from the places registry (else the city list)."""
    r = ctx.get("/places/cities")
    if r.status == 200 and isinstance(r.json, (list, dict)):
        items = r.json if isinstance(r.json, list) else r.json.get("cities") or []
        names = {str(c.get(k)).lower() for c in items if isinstance(c, dict) for k in ("slug", "name") if c.get(k)}
        if names:
            return names, "/places/cities"
    r = ctx.get("/localities/cities")
    if r.status == 200 and isinstance(r.json, list):
        names = set()
        for c in r.json:
            if isinstance(c, str):
                names.add(c.lower())
            elif isinstance(c, dict):
                names |= {str(c.get(k)).lower() for k in ("slug", "name", "city") if c.get(k)}
        return names, "/localities/cities (no registry yet; spelling variants of a launch city also count)"
    return set(), "unavailable"


def live_listings(ctx: runner.Ctx) -> list[dict]:
    out, page = [], 0
    while page < MAX_PAGES:
        r = ctx.get("/search", {"size": 100, "page": page})
        if r.status == 429:
            time.sleep(float(r.headers.get("Retry-After") or 5))
            continue
        if r.status != 200 or not isinstance(r.json, dict):
            raise SystemExit(f"GET /search page {page} answered {r.status}; stopping (nothing was changed)")
        res = r.json.get("results") or {}
        out += [c for c in res.get("content") or [] if isinstance(c, dict)]
        if not res.get("hasNext"):
            break
        page += 1
    return out


def reasons(card: dict, cities: set[str]) -> list[str]:
    why = []
    title = str(card.get("title") or "")
    if TITLE.match(title):
        why.append("test title")
    city = str(card.get("city") or "")
    if TEST_CITY.match(city) or TEST_CITY.match(str(card.get("citySlug") or "")):
        why.append(f"test city {city}")
    elif cities and city.lower() not in cities and str(card.get("citySlug") or "").lower() not in cities:
        why.append(f"city {city!r} is not a launch city")
    return why


def read_manifest(path: Path) -> list[dict]:
    if not path.is_file():
        return []
    runs = []
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            runs.append(json.loads(line))
        except ValueError:
            continue
    return runs


def build_plan(ctx: runner.Ctx, manifest: Path) -> dict:
    cities, source = launch_cities(ctx)
    listings = []
    for card in live_listings(ctx):
        why = reasons(card, cities)
        if why:
            listings.append({"id": card.get("id"), "ref": card.get("ref"), "title": card.get("title"),
                             "city": card.get("city"), "status": "ACTIVE", "why": why})
    runs = [r for r in read_manifest(manifest) if (r.get("baseUrl") or "").rstrip("/") == ctx.base_url.rstrip("/")]
    recorded = {"accounts": [], "orders": [], "listings": []}
    for run in runs:
        for item in run.get("items") or []:
            kind = item.get("kind")
            entry = dict(item, runId=run.get("runId"), script=run.get("script"))
            if kind in ("account", "order", "listing"):
                recorded[kind + "s"].append(entry)
    return {"baseUrl": ctx.base_url, "cityRegistry": source, "liveListings": listings, "recorded": recorded,
            "accountPatterns": ACCOUNT_PATTERNS, "keepAccounts": KEEP_ACCOUNTS, "manifest": str(manifest)}


def print_plan(plan: dict) -> None:
    print(f"Test data on {plan['baseUrl']} (dry run unless --apply; launch cities from {plan['cityRegistry']})")
    print(f"\nLive listings to archive: {len(plan['liveListings'])}")
    for l in plan["liveListings"]:
        print(f"  {l['id']}  {str(l.get('ref') or '-'):8}  {str(l['title'])[:48]:48}  {l['city']}  ({', '.join(l['why'])})")
    rec = plan["recorded"]
    print(f"\nRecorded by earlier runs in {plan['manifest']}:")
    for kind in ("listings", "orders", "accounts"):
        print(f"  {kind}: {len(rec[kind])}")
        for e in rec[kind]:
            label = e.get("email") or e.get("id")
            extra = f" buyer {e['buyer']}" if e.get("buyer") else ""
            print(f"    {label}{extra}  (run {e.get('runId')})")
    print("\nAccounts (no list API; ops step in docs/runbooks/test-data-cleanup.md), patterns:")
    for p in plan["accountPatterns"]:
        print(f"  {p}")
    print("  keep: " + ", ".join(plan["keepAccounts"]))
    print("\nNot visible to this script: DRAFT and PENDING_REVIEW listings (owner or ADMIN views only).")


def apply(ctx: runner.Ctx, plan: dict) -> int:
    failures = 0
    for l in plan["liveListings"] + [{"id": e["id"], "title": "(recorded)"} for e in plan["recorded"]["listings"]]:
        r = ctx.request("DELETE", f"/properties/{l['id']}", query={"reason": "TEST_DATA"}, auth="admin")
        ok = r.status in (200, 204, 404, 410)
        failures += 0 if ok else 1
        print(f"  archive {l['id']} {str(l.get('title'))[:40]} -> {r.status}{'' if ok else '  FAILED'}")
    for o in plan["recorded"]["orders"]:
        r = ctx.get(f"/orders/{o['id']}", auth="admin")
        status = (r.json or {}).get("status") if isinstance(r.json, dict) else None
        if status == "PENDING":
            c = ctx.request("POST", f"/orders/{o['id']}/cancel", auth="admin")
            print(f"  cancel order {o['id']} -> {c.status}")
            failures += 0 if c.status in (200, 409) else 1
        else:
            print(f"  order {o['id']} is {status or r.status}: nothing to cancel")
    return failures


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default=os.environ.get("NIVAS_BASE_URL", "http://localhost:8080"))
    ap.add_argument("--manifest", type=Path, default=manifest_path(), help="leftover manifest to read")
    ap.add_argument("--json", type=Path, help="write the plan as JSON here")
    ap.add_argument("--apply", action="store_true", help="change data (needs --approved; DEC-07)")
    ap.add_argument("--approved", help='who approved the apply run and when, e.g. "tech director, 2027-01-04"')
    ap.add_argument("--allow-remote", action="store_true", help="allow --apply against a non-local host")
    args = ap.parse_args()

    ctx = runner.Ctx(base_url=args.base_url.rstrip("/"))
    host = urllib.parse.urlparse(ctx.base_url).hostname or ""
    if args.apply:
        prod = os.environ.get("NIVAS_PROD_HOST")
        if prod and prod.lower() in ctx.base_url.lower():
            sys.exit(f"refusing --apply against the production host {host}: production starts from a fresh database")
        if not ctx.is_local and not args.allow_remote:
            sys.exit(f"refusing --apply against {host}: pass --allow-remote for a non-local stack")
        if not args.approved:
            sys.exit("refusing --apply without --approved \"<who, when>\" (DEC-07: the tech director approves)")
        try:
            ctx.token("admin")
        except NotRun as e:
            sys.exit(f"refusing --apply: {e}")

    try:
        plan = build_plan(ctx, args.manifest)
    except ConnectionError as e:
        print(f"cannot reach {ctx.base_url}: {e}; nothing was changed", file=sys.stderr)
        return 2
    print_plan(plan)
    if args.json:
        args.json.write_text(json.dumps(plan, indent=2) + "\n", encoding="utf-8")
        print(f"\nplan written to {args.json}")
    if not args.apply:
        print("\nDry run: nothing was changed.")
        return 0
    print(f"\nApplying (approved: {args.approved})")
    failures = apply(ctx, plan)
    print(f"\n{failures} step(s) failed. Then: ops account step, smoke test-data guard, UAT-018 (see the runbook).")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
