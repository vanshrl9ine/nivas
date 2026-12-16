#!/usr/bin/env python3
"""A tiny reference server that answers from the shared fixtures (standard library only).

It exists so the live checks can be proven against the fixtures without a real
stack (``tests/test_contract.py`` runs the checks against it), and as a
reference for how qa2's mock API is expected to pick a fixture. It behaves like
the gateway (§3.8):

* ``/internal/**`` answers 404 (start with ``--internal`` to act as the services
  behind the gateway instead; any ``Authorization`` then counts as the service token);
* every response carries ``X-Robots-Tag: noindex``;
* ``auth: "edge"`` fixtures need ``X-Nivas-Edge-Key`` (any non-empty value
  unless ``--edge-key`` is given); without it the answer is 401.

Choosing a fixture for a request:

1. candidates share the method and path. When no fixture has the exact path, a
   fixture whose path differs only in id-like segments (UUIDs, 8-character
   refs) stands in for authorisation only: the caller gets the 401/403 that
   fixture set would give, else 404 ``not_found``;
2. ``auth``: anonymous requests use fixtures without ``auth`` (401 if every
   candidate needs one). Signed-in requests prefer fixtures with an ``auth`` the
   caller's role satisfies: ``U`` any user, ``S``/``owner`` OWNER or AGENT,
   ``A`` ADMIN, ``service`` the internal service token; a caller no candidate
   allows gets 403 ``forbidden``. The role comes from the access token this
   server hands out on ``POST /api/v1/auth/login`` (``fixture.<role>``, the
   role taken from the email's local part: seeker, owner, agent or admin);
3. ``X-Nivas-Fixture: <fixture id>`` forces a fixture; fixtures with a
   ``scenario`` are served only that way (or by rule 4);
4. conditional headers (``If-None-Match``) must match when a fixture names them;
5. signed tokens: when the query or body carries a ``v1.`` token that does not
   verify with its dev secret, is expired, or has a purpose other than the one
   the endpoint's successful fixtures carry, the candidate whose code is
   ``invalid_token`` answers (scenario or not); when every token verifies,
   ``invalid_token`` fixtures are left out. A fixture query value that is a
   token matches any token-looking value;
6. query: every fixture parameter must equal the request's (booleans as
   ``true``/``false``) and no ``absent`` parameter may be sent; the fixture that
   matches most parameters wins;
7. body: when the fixture has a ``requestShape`` the request body must validate
   against it; the fixture whose ``body`` shares the most top-level values
   with the request wins, ties going to the first fixture in file order.

    python3 scripts/contract/fixture_server.py            # prints the URL (a free port)
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

from nivas_contract import fixtures as fx  # noqa: E402
from nivas_contract import schema, tokens  # noqa: E402
from nivas_contract.sections.common import problem_body  # noqa: E402

ID_SEG = re.compile(r"^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-z]{8})$")
TOKEN = re.compile(r"v1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")
COND = ("if-none-match", "if-modified-since")
ROLE_OK = {
    "U": {"seeker", "owner", "agent", "admin", "user"},
    "S": {"owner", "agent"},
    "owner": {"owner", "agent"},
    "A": {"admin"},
    "service": {"service"},
}


class Choice:
    def __init__(self, fixture=None, status=None, code=None, detail=None):
        self.fixture, self.status, self.code, self.detail = fixture, status, code, detail


def index(docs: dict) -> dict:
    by_key: dict = {}
    for doc in docs.values():
        for fid, f in doc.get("fixtures", {}).items():
            r = f["request"]
            by_key.setdefault((r["method"], r["path"]), []).append((fid, f))
    return by_key


def template_candidates(idx: dict, method: str, path: str) -> list:
    segs = path.split("/")
    out = []
    for (m, p), cands in idx.items():
        ps = p.split("/")
        if m != method or len(ps) != len(segs):
            continue
        if all(a == b or (ID_SEG.match(a) and ID_SEG.match(b)) for a, b in zip(ps, segs)):
            out += cands
    return out


def role_of(headers: dict, internal: bool) -> str | None:
    auth = headers.get("authorization", "")
    if not auth:
        return None
    if internal:
        return "service"
    tok = auth.split(" ", 1)[-1]
    return tok.split(".", 1)[1] if tok.startswith("fixture.") else "user"


def _qstr(v) -> str:
    return str(v).lower() if isinstance(v, bool) else str(v)


def _tokens_in(*values) -> list[str]:
    return [t for v in values for t in TOKEN.findall(json.dumps(v))]


def _purposes(fixtures) -> set:
    """Purposes of the signed tokens that the successful fixtures' requests carry."""
    out = set()
    for _, f in fixtures:
        if 200 <= f["response"]["status"] < 300:
            r = f["request"]
            for t in _tokens_in(r.get("query"), r.get("body")):
                p = tokens.decode(t)
                if isinstance(p, dict) and p.get("u"):
                    out.add(p["u"])
    return out


def _token_ok(t: str, expected: set) -> bool:
    payload = tokens.decode(t)
    if not isinstance(payload, dict) or payload.get("u") not in tokens.PURPOSES:
        return False
    if expected and payload["u"] not in expected:
        return False
    return tokens.verify(payload["u"], t)


def _code(f) -> str | None:
    b = f["response"].get("body")
    return b.get("code") if isinstance(b, dict) else None


def _qmatch(want: str, got) -> bool:
    if got is None:
        return False
    if TOKEN.fullmatch(want):  # any signed-token-looking value stands in; validity is judged separately
        return bool(TOKEN.fullmatch(got))
    return got == want


def choose(cands, *, query: dict, headers: dict, body, role: str | None, edge_key: str | None, reg: dict) -> Choice:
    forced = headers.get("x-nivas-fixture")
    if forced:
        for fid, f in cands:
            if fid == forced:
                return Choice(f)
        return Choice(status=404, code="not_found", detail=f"no fixture {forced} for this request")
    pool = list(cands)

    # conditional requests
    has_cond = any(h in headers for h in COND)

    def cond_of(f):
        return {k.lower(): v for k, v in (f["request"].get("headers") or {}).items() if k.lower() in COND}

    matched_cond = [c for c in pool if cond_of(c[1]) and all(headers.get(k) == v for k, v in cond_of(c[1]).items())]
    pool = matched_cond if (has_cond and matched_cond) else [c for c in pool if not cond_of(c[1])]

    # who may call
    auths = {f["request"].get("auth") for _, f in pool}
    if "edge" in auths:
        sent = headers.get("x-nivas-edge-key")
        if not sent or (edge_key and sent != edge_key):
            return Choice(status=401, code="unauthenticated", detail="The edge key is missing or wrong")
    if role is None:
        anon = [c for c in pool if c[1]["request"].get("auth") in (None, "edge")]
        if not anon:
            return Choice(status=401, code="unauthenticated", detail="Authentication is required")
        pool = anon
    else:
        allowed = [c for c in pool if role in ROLE_OK.get(c[1]["request"].get("auth"), ())]
        open_ = [c for c in pool if c[1]["request"].get("auth") in (None, "edge")]
        if allowed:
            pool = allowed
        elif open_:
            pool = open_
        elif pool:
            return Choice(status=403, code="forbidden", detail="Not allowed for this account")

    # signed tokens the request carries (query or body)
    sent_tokens = _tokens_in(query, body)
    if sent_tokens:
        expected = _purposes(pool)
        # The shape of the request is checked before its tokens (DEC-44): a malformed batch is
        # invalid_parameter even when it also carries a bad token.
        shapes = [f.get("requestShape") for _, f in pool if f.get("requestShape")]
        well_formed = body is None or not shapes or any(
            not schema.validate(fx.resolve_shape(rs, reg), body) for rs in shapes)
        if well_formed and not all(_token_ok(t, expected) for t in sent_tokens):
            bad = [c for c in pool if _code(c[1]) == "invalid_token"]
            if bad:
                return Choice(bad[0][1])
        else:
            pool = [c for c in pool if _code(c[1]) != "invalid_token"]
    pool = [c for c in pool if not c[1].get("scenario")]

    # query
    scored = []
    for fid, f in pool:
        rq = f["request"]
        fq = {k: _qstr(v) for k, v in (rq.get("query") or {}).items()}
        if not all(_qmatch(v, query.get(k)) for k, v in fq.items()):
            continue
        if any(k in query for k in rq.get("absent") or ()):
            continue
        scored.append((len(fq), fid, f))
    if not scored:
        return Choice()
    best = max(s[0] for s in scored)
    pool = [(fid, f) for n, fid, f in scored if n == best]

    # body
    if body is not None:
        shaped = []
        for fid, f in pool:
            rs = f.get("requestShape")
            if rs and schema.validate(fx.resolve_shape(rs, reg), body):
                continue
            shaped.append((fid, f))
        pool = shaped
        if not pool:
            return Choice()

        def overlap(f):
            want = f["request"].get("body")
            if isinstance(want, dict) and isinstance(body, dict):
                return sum(1 for k, v in want.items() if body.get(k) == v)
            return int(want == body)

        top = max(overlap(f) for _, f in pool)
        pool = [c for c in pool if overlap(c[1]) == top]
    return Choice(pool[0][1])


def make_handler(idx, *, internal: bool = False, edge_key: str | None = None):
    reg = fx.shape_registry()

    class H(BaseHTTPRequestHandler):
        def log_message(self, *a):  # quiet
            pass

        def _send(self, status, body, headers=None):
            raw = b""
            headers = dict(headers or {})
            if body is not None:
                if isinstance(body, str):
                    raw = body.encode()
                else:
                    raw = json.dumps(body).encode()
                    headers.setdefault("Content-Type", "application/json")
            self.send_response(status)
            for k, v in headers.items():
                self.send_header(k, v)
            self.send_header("X-Robots-Tag", "noindex")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            if raw and self.command != "HEAD":
                self.wfile.write(raw)

        def _problem(self, status, code, detail):
            self._send(status, problem_body(status, code, detail), {"Content-Type": "application/problem+json"})

        def _handle(self):
            u = urllib.parse.urlsplit(self.path)
            query = {k: v[-1] for k, v in urllib.parse.parse_qs(u.query, keep_blank_values=True).items()}
            n = int(self.headers.get("Content-Length") or 0)
            raw = self.rfile.read(n) if n else b""
            body = None
            if raw:
                try:
                    body = json.loads(raw)
                except ValueError:
                    body = raw.decode("utf-8", "replace")
            headers = {k.lower(): v for k, v in self.headers.items()}
            if u.path.startswith("/internal/") and not internal:
                return self._problem(404, "not_found", "No such endpoint")
            role = role_of(headers, internal)
            exact = idx.get((self.command, u.path), [])
            cands = exact or template_candidates(idx, self.command, u.path)
            if not cands:
                return self._problem(404, "not_found", "No such endpoint")
            c = choose(cands, query=query, headers=headers, body=body, role=role, edge_key=edge_key, reg=reg)
            if c.status:
                return self._problem(c.status, c.code, c.detail)
            if c.fixture is None or (not exact and c.fixture["response"]["status"] not in (401, 403)):
                return self._problem(404, "not_found", "Nothing matches this request")
            resp = dict(c.fixture["response"])
            if (self.command, u.path) == ("POST", "/api/v1/auth/login") and resp["status"] == 200 \
                    and isinstance(body, dict):
                local = str(body.get("email", "")).split("@")[0].lower()
                r = next((x for x in ("seeker", "owner", "agent", "admin") if local.startswith(x)), "user")
                resp["body"] = {**resp["body"], "accessToken": f"fixture.{r}"}
            self._send(resp["status"], resp.get("body"), resp.get("headers"))

        do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = _handle

    return H


def serve(port: int, host: str = "127.0.0.1", **kw) -> ThreadingHTTPServer:
    srv = ThreadingHTTPServer((host, port), make_handler(index(fx.load()), **kw))
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", type=int, default=0, help="default: a free port (9109 belongs to the Razorpay stub)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--internal", action="store_true", help="serve /internal/** (act as the services, not the gateway)")
    ap.add_argument("--edge-key", help="the only X-Nivas-Edge-Key value accepted (default: any non-empty value)")
    args = ap.parse_args()
    srv = ThreadingHTTPServer((args.host, args.port),
                              make_handler(index(fx.load()), internal=args.internal, edge_key=args.edge_key))
    print(f"serving fixtures on http://{args.host}:{srv.server_address[1]}", flush=True)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
