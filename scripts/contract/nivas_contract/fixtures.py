"""Build, load, validate and export the shared fixtures (the JSON qa2's mock API serves)."""

from __future__ import annotations

import json
import re
from pathlib import Path

from . import pii, schema, tokens
from .runner import FIXTURE_DIR, parse_cache_control
from .sections import MODULES, TICKET
from .sections.common import problem

FORMAT_VERSION = 1
_PROBLEM = re.compile(r"^problem:([a-z_]+):(\d{3})$")
_TOKEN_IN_TEXT = re.compile(r"v1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")


def shape_registry() -> dict:
    reg: dict = {"NoBody": schema.Null()}
    for m in MODULES:
        for k, v in m.SHAPES.items():
            if k in reg and reg[k] is not v:
                raise RuntimeError(f"shape {k} defined twice")
            reg[k] = v
    return reg


def resolve_shape(name: str, reg: dict | None = None) -> schema.Shape:
    reg = reg or shape_registry()
    m = _PROBLEM.match(name)
    if m:
        return problem(m.group(1), int(m.group(2)))
    if name not in reg:
        raise KeyError(f"unknown shape {name!r}")
    return reg[name]


def request_key(f: dict) -> str:
    """What a mock can see of a request: two fixtures with the same key need a scenario to tell them apart."""
    r = f.get("request") or {}
    return json.dumps({k: r.get(k) for k in ("method", "path", "query", "absent", "body", "auth", "headers")},
                      sort_keys=True)


def _with_scenarios(modules) -> dict[str, dict]:
    """Module -> fixtures, where every fixture whose request is identical to an earlier one's gets
    ``scenario: <its id>`` unless it names one. The default (served without a scenario) is the first
    2xx fixture of the group, else the first in file order."""
    groups: dict[str, list] = {}
    for m in modules:
        for fid, f in m.FIXTURES.items():
            groups.setdefault(request_key(f), []).append(fid)
    alt: set[str] = set()
    for fids in groups.values():
        if len(fids) < 2:
            continue
        allf = {fid: f for m in modules for fid, f in m.FIXTURES.items() if fid in fids}
        plain = [fid for fid in fids if not allf[fid].get("scenario")]
        ok = [fid for fid in plain if 200 <= allf[fid]["response"]["status"] < 300]
        default = (ok or plain or [None])[0]
        alt.update(fid for fid in plain if fid != default)
    out = {}
    for m in modules:
        fixtures = {}
        for fid, f in m.FIXTURES.items():
            if fid in alt:
                f = dict(f)
                f["scenario"] = fid
            fixtures[fid] = f
        out[m.__name__] = fixtures
    return out


def build() -> dict[str, dict]:
    """Section file name -> document, generated from the section modules."""
    docs = {}
    with_scen = _with_scenarios(MODULES)
    for m in MODULES:
        doc = {
            "formatVersion": FORMAT_VERSION,
            "section": m.SECTION,
            "title": m.TITLE,
            "ticket": TICKET[m.__name__.rsplit(".", 1)[1]],
            "generatedBy": "python3 scripts/contract/run.py --build-fixtures",
            "fixtures": with_scen[m.__name__],
        }
        if getattr(m, "EXAMPLES", None):
            doc["examples"] = m.EXAMPLES
        docs[m.FILE] = doc
    return docs


def dumps(doc: dict) -> str:
    return json.dumps(doc, indent=2, ensure_ascii=False) + "\n"


def write(dir_: Path = FIXTURE_DIR) -> list[Path]:
    dir_.mkdir(parents=True, exist_ok=True)
    out = []
    for name, doc in build().items():
        p = dir_ / name
        p.write_text(dumps(doc))
        out.append(p)
    return out


def load(dir_: Path = FIXTURE_DIR) -> dict[str, dict]:
    return {p.name: json.loads(p.read_text()) for p in sorted(dir_.glob("3.*.json"))}


def stale(dir_: Path = FIXTURE_DIR) -> list[str]:
    """Files whose committed JSON differs from what the modules generate."""
    want = build()
    bad = []
    for name, doc in want.items():
        p = dir_ / name
        if not p.exists() or p.read_text() != dumps(doc):
            bad.append(name)
    extra = {p.name for p in dir_.glob("3.*.json")} - set(want)
    return bad + sorted(extra)


def validate_fixture(fid: str, f: dict, reg: dict) -> list[str]:
    errs: list[str] = []
    resp, req = f.get("response") or {}, f.get("request") or {}
    status = resp.get("status")
    if not isinstance(status, int):
        return [f"{fid}: response.status missing"]
    try:
        shape = resolve_shape(f.get("shape", ""), reg)
    except KeyError as e:
        return [f"{fid}: {e}"]
    errs += [f"{fid}: {e}" for e in schema.validate(shape, resp.get("body"))]
    if status in (204, 304) and resp.get("body") is not None:
        errs.append(f"{fid}: {status} must have no body")
    if status >= 400 and _PROBLEM.match(f.get("shape", "")) and \
            (resp.get("headers") or {}).get("Content-Type") != "application/problem+json":
        errs.append(f"{fid}: error fixture must be application/problem+json")
    if not str(req.get("path", "")).startswith(("/api/v1/", "/internal/", "/actuator/")):
        errs.append(f"{fid}: request.path must be absolute (/api/v1/…, /internal/…)")
    if req.get("method") not in ("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD"):
        errs.append(f"{fid}: request.method {req.get('method')!r}")
    if f.get("requestShape"):
        try:
            rs = resolve_shape(f["requestShape"], reg)
            errs += [f"{fid}: request {e}" for e in schema.validate(rs, req.get("body"))]
        except KeyError as e:
            errs.append(f"{fid}: {e}")
    cc = (resp.get("headers") or {}).get("Cache-Control")
    if cc is not None and not parse_cache_control(cc):
        errs.append(f"{fid}: unparseable Cache-Control {cc!r}")
    if not f.get("private") and req.get("auth") in (None, "edge"):
        errs += [f"{fid}: {x}" for x in pii.pii_findings(resp.get("body"))]
    # every signed token a fixture serves must verify with the dev secret of its purpose
    for t in _TOKEN_IN_TEXT.findall(json.dumps(resp.get("body"))):
        payload = tokens.decode(t)
        if not isinstance(payload, dict) or payload.get("u") not in tokens.PURPOSES:
            errs.append(f"{fid}: token {t[:24]}… has no known purpose")
        elif not tokens.verify(payload["u"], t, check_expiry=False):
            errs.append(f"{fid}: token {t[:24]}… does not verify with the {payload['u']} dev secret")
    return errs


def validate_all(docs: dict[str, dict] | None = None) -> tuple[int, list[str]]:
    docs = docs if docs is not None else load()
    reg = shape_registry()
    errs: list[str] = []
    n = 0
    seen: dict[str, str] = {}
    default_for: dict[str, str] = {}
    for name, doc in docs.items():
        for fid, f in (doc.get("fixtures") or {}).items():
            n += 1
            if fid in seen:
                errs.append(f"{name}: fixture id {fid} also in {seen[fid]}")
            seen[fid] = name
            if not f.get("scenario"):
                k = request_key(f)
                if k in default_for:
                    errs.append(f"{name}: {fid} has the same request as {default_for[k]}; give one a scenario")
                default_for.setdefault(k, fid)
            errs += [f"{name}: {e}" for e in validate_fixture(fid, f, reg)]
    return n, errs


def export_bundle(path: str) -> int:
    docs = load()
    bundle = {"formatVersion": FORMAT_VERSION, "source": "nivas scripts/contract/fixtures", "files": docs}
    Path(path).write_text(json.dumps(bundle, indent=1, ensure_ascii=False) + "\n")
    return sum(len(d.get("fixtures", {})) for d in docs.values())
