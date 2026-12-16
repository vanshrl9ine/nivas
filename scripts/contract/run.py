#!/usr/bin/env python3
"""Nivas API contract checks (backlog §3; QA1-B §3.1-3.9, QA1-H §3.10-3.17).

Standard library only. Three jobs:

  python3 scripts/contract/run.py                      # validate the shared fixtures (no network)
  python3 scripts/contract/run.py --base-url http://localhost:8080
                                                       # live checks against a gateway or qa2's mock API
  python3 scripts/contract/run.py --build-fixtures     # regenerate fixtures/*.json from the section modules

Live runs are read-only unless --write is given. Checks for contracts that have
not landed yet are listed in pending.json with the ticket they wait on: they run
and report PENDING instead of failing the run. A pending check that passes is
reported FIXED (remove it from pending.json). --strict fails on PENDING, FIXED
and NOTRUN as well (use it for the release candidate).

Exit codes: 0 ok, 1 a check or fixture failed, 2 usage or connection error.
"""

from __future__ import annotations

import argparse
import os
import sys
import urllib.parse
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

from nivas_contract import fixtures, runner, tokens  # noqa: E402
from nivas_contract.sections import all_checks  # noqa: E402


def _refuse_remote_write(base_url: str, write: bool, allow_remote: bool) -> None:
    host = urllib.parse.urlparse(base_url).hostname or ""
    prod = os.environ.get("NIVAS_PROD_HOST")
    if prod and prod in base_url and write:
        sys.exit(f"refusing --write against the production host {prod}")
    if write and host not in runner.LOCAL_HOSTS and not allow_remote:
        sys.exit(f"refusing --write against {host}: pass --allow-remote for a non-local stack")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", help="gateway or mock root, e.g. http://localhost:8080 (live checks)")
    ap.add_argument("--only", action="append", default=[], help="run checks whose id starts with this (repeatable)")
    ap.add_argument("--write", action="store_true", help="also run checks that create data or spend shared budgets")
    ap.add_argument("--allow-remote", action="store_true", help="allow --write against a non-local host")
    ap.add_argument("--strict", action="store_true", help="PENDING, FIXED and NOTRUN also fail the run")
    ap.add_argument("--gone-ref", default=os.environ.get("NIVAS_CONTRACT_GONE_REF"),
                    help="ref of a once-published, now closed listing (410 checks)")
    ap.add_argument("--edge-key", default=os.environ.get("NIVAS_INTERNAL_API_KEY"),
                    help="X-Nivas-Edge-Key for edge-only endpoints (value is never printed)")
    ap.add_argument("--fixture-refs", action="store_true",
                    help="target serves the shared fixtures (qa2 mock): use the fixture refs for GONE etc.")
    ap.add_argument("--junit", help="write a JUnit XML report here")
    ap.add_argument("--verbose", "-v", action="store_true")
    ap.add_argument("--list", action="store_true", help="list live check ids with their pending ticket")
    ap.add_argument("--build-fixtures", action="store_true", help="regenerate fixtures/*.json")
    ap.add_argument("--export", metavar="FILE", help="write every fixture file and example into one JSON bundle")
    ap.add_argument("--mint-promo", metavar="PLACEMENT,SURFACE,LISTING,SCOPE,POSITION[,CHANNEL]",
                    help="print a fresh promo token signed with NIVAS_PROMOTION_TOKEN_SECRET (or the dev default)")
    args = ap.parse_args(argv)

    if args.mint_promo:
        parts = args.mint_promo.split(",")
        if len(parts) not in (5, 6):
            ap.error("--mint-promo needs 5 or 6 comma-separated values")
        p, s, l, k, n, *c = parts
        print(tokens.sign("promo", {"p": p, "s": s, "l": l, "k": k, "n": int(n), "c": (c or ["WEB"])[0]}))
        return 0

    if args.build_fixtures:
        for p in fixtures.write():
            print(f"wrote {p.relative_to(Path.cwd()) if p.is_relative_to(Path.cwd()) else p}")
    if args.export:
        n = fixtures.export_bundle(args.export)
        print(f"exported {n} fixtures to {args.export}")

    checks = all_checks()
    pending = runner.load_pending()
    if args.list:
        for c in checks:
            w = runner.waiting_on(pending, c.id)
            flag = " [--write]" if c.writes else ""
            print(f"{c.id:<48} {('waiting on ' + w) if w else 'expected to pass'}{flag}")
        print(f"\n{len(checks)} live checks")
        return 0

    if not args.base_url:
        if args.build_fixtures or args.export:
            pass
        n, errs = fixtures.validate_all()
        stale = fixtures.stale()
        for e in errs:
            print(f"FAIL    fixture {e}")
        for s in stale:
            print(f"FAIL    fixture file {s} is out of date: run --build-fixtures")
        unknown = [k for k in pending if not any(c.id == k or (k.endswith('*') and c.id.startswith(k[:-1]))
                                                 for c in checks)]
        for k in unknown:
            print(f"FAIL    pending.json entry {k!r} matches no check")
        ok = not errs and not stale and not unknown
        print(f"{n} fixtures in {len(fixtures.load())} files: {'valid' if ok else 'INVALID'}")
        return 0 if ok else 1

    _refuse_remote_write(args.base_url, args.write, args.allow_remote)
    if args.only:
        checks = [c for c in checks if any(c.id.startswith(o) for o in args.only)]
    ctx = runner.Ctx(args.base_url, write=args.write, gone_ref=args.gone_ref, edge_key=args.edge_key,
                     fixture_refs=args.fixture_refs)
    try:
        ctx.client.request("GET", "/api/v1/localities/cities")
    except ConnectionError as e:
        print(f"cannot reach {args.base_url}: {e}", file=sys.stderr)
        return 2
    results = runner.run_checks(ctx, checks, pending)
    counts = runner.report(results, verbose=args.verbose)
    if args.junit:
        runner.write_junit(results, args.junit)
    bad = counts.get("FAIL", 0)
    if args.strict:
        bad += counts.get("PENDING", 0) + counts.get("FIXED", 0) + counts.get("NOTRUN", 0)
    if counts.get("FIXED"):
        print("Some pending checks now pass: remove them from scripts/contract/pending.json.")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
