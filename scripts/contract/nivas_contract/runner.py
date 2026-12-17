"""Live contract checks: context, assertions, pending list and reporting."""

from __future__ import annotations

import json
import re
import time
import urllib.parse
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable
from xml.sax.saxutils import escape, quoteattr

from . import pii, schema
from .http import Client, Response

ROOT = Path(__file__).resolve().parents[1]
PENDING_FILE = ROOT / "pending.json"
FIXTURE_DIR = ROOT / "fixtures"

# Local demo seed accounts (scripts/seed-demo.py). Used only when the target is
# localhost; any other host needs NIVAS_CONTRACT_<ROLE>_EMAIL/_PASSWORD.
DEMO_ACCOUNTS = {
    "seeker": "seeker@nivas.demo",
    "owner": "owner@nivas.demo",
    "agent": "agent@nivas.demo",
}
DEMO_PASSWORD = "demo-password-1234"
LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1"}


class NotRun(Exception):
    """The check could not run (missing data, credentials or --write)."""


class Stop(Exception):
    """A fatal assertion failed; later assertions would be noise."""


class Asserter:
    def __init__(self):
        self.errors: list[str] = []
        self.notes: list[str] = []

    # -- basic
    def fail(self, msg: str) -> None:
        self.errors.append(msg)

    def that(self, cond: bool, msg: str) -> bool:
        if not cond:
            self.errors.append(msg)
        return bool(cond)

    def note(self, msg: str) -> None:
        self.notes.append(msg)

    # -- HTTP
    def status(self, r: Response, *expected: int) -> None:
        if r.status not in expected:
            self.errors.append(f"expected HTTP {'/'.join(map(str, expected))}, got {r.short()}")
            raise Stop()

    def shape(self, r_or_value, shape: schema.Shape, label: str = "body") -> None:
        value = r_or_value.json if isinstance(r_or_value, Response) else r_or_value
        if isinstance(r_or_value, Response) and value is None and r_or_value.raw.strip():
            self.errors.append(f"{label}: not JSON: {r_or_value.raw[:120]!r}")
            return
        errs = schema.validate(shape, value)
        for e in errs[:8]:
            self.errors.append(f"{label} {e}")
        if len(errs) > 8:
            self.errors.append(f"{label}: … {len(errs) - 8} more shape errors")

    def problem(self, r: Response, status: int, code: str) -> None:
        """§3.0.1: errors are application/problem+json with the documented code."""
        self.status(r, status)
        from .sections.common import problem as problem_shape
        self.shape(r, problem_shape(code, status))
        if r.content_type != "application/problem+json":
            self.errors.append(f"Content-Type {r.content_type!r}, expected application/problem+json")

    def header(self, r: Response, name: str, pattern: str | None = None) -> str | None:
        v = r.headers.get(name)
        if v is None:
            self.errors.append(f"missing header {name}")
            return None
        if pattern and not re.search(pattern, v):
            self.errors.append(f"header {name}: {v!r} does not match {pattern}")
        return v

    def cache(self, r: Response, expected: str) -> None:
        got = parse_cache_control(r.headers.get("Cache-Control") or "")
        want = parse_cache_control(expected)
        for k, v in want.items():
            if k not in got:
                self.errors.append(f"Cache-Control {r.headers.get('Cache-Control')!r} lacks {k}" +
                                   (f"={v}" if v else "") + f" (expected {expected!r})")
            elif v is not None and got[k] != v:
                self.errors.append(f"Cache-Control {k}={got[k]}, expected {v}")
        if "public" in want:
            for bad in ("private", "no-store", "no-cache"):
                if bad in got:
                    self.errors.append(f"public read sends Cache-Control {bad} ({r.headers.get('Cache-Control')!r})")
        if r.headers.get("Pragma") and "public" in want:
            self.errors.append(f"public read sends Pragma: {r.headers.get('Pragma')}")

    def no_pii(self, r: Response, label: str = "anonymous body") -> None:
        found = pii.pii_findings(r.json) if r.json is not None else []
        if r.json is None and r.raw:
            # not JSON: scan the raw text
            found = pii.pii_findings(r.raw)
        for f in found[:5]:
            self.errors.append(f"{label}: {f}")

    def no_exponent(self, r: Response) -> None:
        bad = pii.exponent_numbers(r.raw)
        if bad:
            self.errors.append(f"numbers with an exponent in the body (money must be plain): {bad}")

    def conditional_304(self, ctx: "Ctx", r: Response, path: str, query: dict | None = None,
                        auth: str | None = None) -> None:
        etag = r.headers.get("ETag")
        if not etag:
            self.errors.append("no ETag, so If-None-Match cannot be checked")
            return
        r2 = ctx.get(path, query, auth=auth, headers={"If-None-Match": etag})
        if r2.status != 304:
            self.errors.append(f"If-None-Match {etag} gave {r2.status}, expected 304")
        elif r2.raw.strip():
            self.errors.append("304 response has a body")


def dig(value, *keys, default=None):
    """Safe nested lookup: dig(body, "city", "slug")."""
    cur = value
    for k in keys:
        if isinstance(cur, dict) and k in cur:
            cur = cur[k]
        elif isinstance(cur, list) and isinstance(k, int) and -len(cur) <= k < len(cur):
            cur = cur[k]
        else:
            return default
    return cur


def parse_cache_control(v: str) -> dict:
    out = {}
    for part in v.split(","):
        part = part.strip().lower()
        if not part:
            continue
        if "=" in part:
            k, val = part.split("=", 1)
            out[k.strip()] = val.strip().strip('"')
        else:
            out[part] = None
    return out


@dataclass
class LiveCheck:
    id: str
    title: str
    fn: Callable[["Ctx", Asserter], None]
    section: str = ""
    writes: bool = False
    run_last: bool = False


@dataclass
class Result:
    check: LiveCheck
    status: str  # PASS FAIL PENDING FIXED NOTRUN
    detail: str = ""
    waiting_on: str | None = None
    ms: float = 0.0


@dataclass
class Ctx:
    base_url: str
    write: bool = False
    gone_ref: str | None = None
    edge_key: str | None = None
    fixture_refs: bool = False
    client: Client = field(init=False)
    _tokens: dict = field(default_factory=dict)
    _cache: dict = field(default_factory=dict)
    # Unique per run, for Idempotency-Keys: a fixed key replays an earlier run's (since cancelled) order.
    run_id: str = field(default_factory=lambda: time.strftime("%Y%m%d%H%M%S", time.gmtime()))

    def __post_init__(self):
        self.client = Client(self.base_url)

    # -- requests
    def api(self, path: str) -> str:
        return path if path.startswith("/api/") or path.startswith("/internal") or path.startswith("/actuator") \
            else "/api/v1" + path

    def get(self, path, query=None, auth=None, headers=None) -> Response:
        return self.request("GET", path, query=query, auth=auth, headers=headers)

    def request(self, method, path, query=None, body=None, auth=None, headers=None, form=None) -> Response:
        h = dict(headers or {})
        if auth:
            h["Authorization"] = f"Bearer {self.token(auth)}"
        return self.client.request(method, self.api(path), query=query, body=body, headers=h, form=form)

    @property
    def is_local(self) -> bool:
        return (urllib.parse.urlparse(self.base_url).hostname or "") in LOCAL_HOSTS

    # -- auth
    def token(self, role: str) -> str:
        if role in self._tokens:
            return self._tokens[role]
        import os
        email = os.environ.get(f"NIVAS_CONTRACT_{role.upper()}_EMAIL")
        password = os.environ.get(f"NIVAS_CONTRACT_{role.upper()}_PASSWORD")
        if not email and self.is_local:
            email, password = DEMO_ACCOUNTS.get(role), DEMO_PASSWORD
        if not email or not password:
            raise NotRun(f"no {role} credentials (set NIVAS_CONTRACT_{role.upper()}_EMAIL/_PASSWORD)")
        r = self.client.request("POST", "/api/v1/auth/login", body={"email": email, "password": password})
        tok = (r.json or {}).get("accessToken") if isinstance(r.json, dict) else None
        if r.status != 200 or not tok:
            raise NotRun(f"cannot sign in as {role}: HTTP {r.status}")
        self._tokens[role] = tok
        self._cache[f"user:{role}"] = (r.json or {}).get("user") or {}
        return tok

    def user(self, role: str) -> dict:
        self.token(role)
        return self._cache.get(f"user:{role}") or {}

    # -- discovery
    def summaries(self, **query) -> list[dict]:
        key = "summaries:" + json.dumps(query, sort_keys=True)
        if key not in self._cache:
            r = self.get("/search", {"size": 20, **query})
            items = []
            if r.status == 200 and isinstance(r.json, dict):
                res = r.json.get("results")
                if isinstance(res, dict):
                    items = res.get("content") or []
            self._cache[key] = [i for i in items if isinstance(i, dict)]
        return self._cache[key]

    def live_listing(self, **query) -> dict:
        items = self.summaries(**query)
        if not items:
            raise NotRun("no ACTIVE listing found through GET /search")
        with_ref = [i for i in items if isinstance(i.get("ref"), str)]
        return (with_ref or items)[0]

    def live_ref(self) -> str:
        item = self.live_listing()
        ref = item.get("ref")
        if not isinstance(ref, str):
            raise Stop("search results carry no `ref` yet (BE2-01), so no live ref can be discovered")
        return ref

    def need_gone_ref(self) -> str:
        if self.gone_ref:
            return self.gone_ref
        if self.fixture_refs:
            return "g0nerntd"
        raise NotRun("needs a closed listing ref: pass --gone-ref, or --fixture-refs against the mock "
                      "(the seeded closed listing arrives with QA1-D)")


# DEC-75: a pending line names an open item by id, the lane that fixes it and its priority.
LANES = ("be1", "be2", "be3", "fe1", "fe2", "qa1", "qa2")
PRIORITIES = ("P0", "P1", "P2")
PENDING_ITEM = re.compile(r"""^(?:
      (?P<ticket>(?:BE[1-3]|FE[12])-\d{2})          # backlog ticket: BE1-10
    | (?P<qa>QA[12]-[A-Z]{1,2})                      # QA backlog ticket: QA1-D
    | (?P<defect>W\d+-QA[12]-(?:BE[1-3]|FE[12])-\d+) # filed defect: W2-QA1-BE2-1
    | (?P<web>W\d+-(?:BE[1-3]|FE[12]|QA[12])-\d+)    # review finding: W1-FE1-1
    | (?P<lane>[BFQ][1-3]-W\d+-\d+)                   # review finding: B1-W1-3, Q1-W1-2
)$""", re.X)
PENDING_KEYS = {"ticket", "owner", "priority", "note"}


def item_owner(item: str) -> str | None:
    """The lane that owns an item id (BE2-04 -> be2, B1-W1-3 -> be1, W2-QA1-BE2-1 -> be2)."""
    m = PENDING_ITEM.match(item)
    if not m:
        return None
    if m["ticket"] or m["qa"] or m["web"]:
        return item.split("-")[-2 if m["web"] else 0].lower()
    if m["defect"]:
        return item.split("-")[2].lower()
    return {"B": "be", "F": "fe", "Q": "qa"}[item[0]] + item[1]


def parse_pending_value(value: str) -> dict:
    """The it-pending.properties form: 'BE1-10[,B1-W1-3] | owner=be1 | priority=P1[ | note]'."""
    parts = [p.strip() for p in value.split("|")]
    entry: dict = {"ticket": parts[0]}
    notes = []
    for part in parts[1:]:
        k, sep, v = part.partition("=")
        if sep and k.strip() in ("owner", "priority"):
            entry[k.strip()] = v.strip()
        else:
            notes.append(part)
    if notes:
        entry["note"] = " | ".join(notes)
    return entry


def pending_problems(key: str, value) -> list[str]:
    """Why a pending line breaks DEC-75 (empty when it is fine). The caller checks the key names a check."""
    if isinstance(value, str):
        value = parse_pending_value(value)
    if not isinstance(value, dict):
        return ["the value is not an object {ticket, owner, priority, note?}"]
    problems = [f"unknown field {k!r}" for k in value if k not in PENDING_KEYS]
    items = [i.strip() for i in str(value.get("ticket", "")).split(",") if i.strip()]
    if not items:
        problems.append("names no ticket, review finding or filed defect")
    for i in items:
        if not PENDING_ITEM.match(i):
            problems.append(f"{i!r} is not a backlog ticket, review finding or filed defect id")
    owner = value.get("owner")
    if owner not in LANES:
        problems.append(f"owner {owner!r} is not one of {', '.join(LANES)}")
    elif items and all(PENDING_ITEM.match(i) for i in items) and owner not in {item_owner(i) for i in items}:
        problems.append(f"owner {owner} fixes none of {', '.join(items)}")
    if value.get("priority") not in PRIORITIES:
        problems.append(f"priority {value.get('priority')!r} is not P0, P1 or P2")
    if "note" in value and not isinstance(value["note"], str):
        problems.append("note is not text")
    return problems


def pending_key_matches(key: str, check_ids) -> bool:
    if key.endswith("*"):
        return any(c.startswith(key[:-1]) for c in check_ids)
    return key in check_ids


def validate_pending_file(path: Path, check_ids) -> list[str]:
    """Every problem in a *pending.json file: a line without an allowed id, owner or priority, or no real check."""
    data = json.loads(path.read_text())
    out = []
    for key, value in data.items():
        if key.startswith("_"):
            continue
        if not pending_key_matches(key, check_ids):
            out.append(f"{key}: matches no check")
        if not isinstance(value, dict):
            out.append(f"{key}: write it as {{\"ticket\": ..., \"owner\": ..., \"priority\": ..., \"note\": ...}}")
            continue
        out.extend(f"{key}: {p}" for p in pending_problems(key, value))
    return out


def load_pending(path: Path | None = None) -> dict:
    path = path or PENDING_FILE
    if not path.exists():
        return {}
    data = json.loads(path.read_text())
    return {k: v for k, v in data.items() if not k.startswith("_")}


def describe_pending(value) -> str:
    """'BE1-10 (be1, P1) note' for reports, JUnit and --list."""
    if isinstance(value, str):
        value = parse_pending_value(value)
    text = f"{value.get('ticket', '?')} ({value.get('owner', '?')}, {value.get('priority', '?')})"
    return text + (f" {value['note']}" if value.get("note") else "")


def waiting_on(pending: dict, check_id: str) -> str | None:
    best = None
    for key, v in pending.items():
        if key == check_id or (key.endswith("*") and check_id.startswith(key[:-1])):
            if best is None or len(key) > len(best[0]):
                best = (key, v)
    if best is None:
        return None
    return describe_pending(best[1])


def run_checks(ctx: Ctx, checks: list[LiveCheck], pending: dict) -> list[Result]:
    ordered = [c for c in checks if not c.run_last] + [c for c in checks if c.run_last]
    results = []
    for c in ordered:
        a = Asserter()
        wait = waiting_on(pending, c.id)
        t0 = time.monotonic()
        try:
            if c.writes and not ctx.write:
                raise NotRun("writes data; run with --write")
            c.fn(ctx, a)
            status = "FAIL" if a.errors else "PASS"
        except NotRun as e:
            results.append(Result(c, "NOTRUN", str(e), wait, (time.monotonic() - t0) * 1000))
            continue
        except Stop as e:
            if e.args:
                a.errors.append(str(e.args[0]))
            status = "FAIL"
        except ConnectionError as e:
            a.errors.append(str(e))
            status = "FAIL"
        except (AttributeError, TypeError, KeyError, IndexError, ValueError) as e:
            # the response had an unexpected shape the check could not walk
            a.errors.append(f"unexpected response shape ({type(e).__name__}: {e})")
            status = "FAIL"
        ms = (time.monotonic() - t0) * 1000
        if wait and status == "FAIL":
            status = "PENDING"
        elif wait and status == "PASS":
            status = "FIXED"
        detail = "; ".join(a.errors) if a.errors else "; ".join(a.notes)
        results.append(Result(c, status, detail, wait, ms))
    return results


def report(results: list[Result], out=None, verbose: bool = False, pending_name: str = "pending.json") -> dict:
    import sys
    out = out or sys.stdout
    counts: dict[str, int] = {}
    for r in results:
        counts[r.status] = counts.get(r.status, 0) + 1
        tag = f"{r.status:<7}"
        line = f"{tag} {r.check.id}  {r.check.title}"
        if r.status == "PENDING":
            line += f"  [waiting on {r.waiting_on}]"
        if r.status == "FIXED":
            line += f"  [listed as waiting on {r.waiting_on}: now passes, remove it from {pending_name}]"
        if r.detail and (r.status != "PASS" or verbose):
            d = r.detail if verbose else r.detail[:400]
            line += f"\n          {d}"
        print(line, file=out)
    total = len(results)
    waiting = [r for r in results if r.status == "PENDING"]
    if waiting:
        # DEC-75 (e): every run prints its pending list with id, owner, priority and the first failure line
        print(f"\npending ({pending_name}):", file=out)
        for r in waiting:
            first = (r.detail or "").split("; ")[0][:200]
            print(f"  {r.check.id}  {r.waiting_on}  | {first}", file=out)
    summary = ", ".join(f"{k} {v}" for k, v in sorted(counts.items()))
    print(f"\n{total} checks: {summary}", file=out)
    return counts


def write_junit(results: list[Result], path: str, suite: str = "nivas-contract") -> None:
    cases = []
    fails = sum(1 for r in results if r.status == "FAIL")
    skipped = sum(1 for r in results if r.status in ("PENDING", "NOTRUN"))
    for r in results:
        name = quoteattr(f"{r.check.id} {r.check.title}")
        cls = quoteattr(f"contract.{r.check.section or 'misc'}")
        inner = ""
        if r.status == "FAIL":
            inner = f"<failure message={quoteattr(r.detail[:500])}>{escape(r.detail)}</failure>"
        elif r.status == "PENDING":
            inner = f"<skipped message={quoteattr('waiting on ' + str(r.waiting_on) + ': ' + r.detail[:300])}/>"
        elif r.status == "NOTRUN":
            inner = f"<skipped message={quoteattr('not run: ' + r.detail[:300])}/>"
        elif r.status == "FIXED":
            inner = f"<system-out>{escape('passes but listed in pending.json as waiting on ' + str(r.waiting_on))}</system-out>"
        cases.append(f'  <testcase classname={cls} name={name} time="{r.ms / 1000:.3f}">{inner}</testcase>')
    xml = (f'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="{suite}" tests="{len(results)}" '
           f'failures="{fails}" skipped="{skipped}">\n' + "\n".join(cases) + "\n</testsuite>\n")
    Path(path).write_text(xml)
