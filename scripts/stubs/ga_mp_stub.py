#!/usr/bin/env python3
"""GA4 Measurement Protocol stub that records events (QA1-I; BE2-26 server-side purchase, F-36). Port 9129.

    python3 scripts/stubs/ga_mp_stub.py [--port 9129]

Point monetization at it with NIVAS_GA_MP_ENABLED=true and NIVAS_GA_MP_BASE_URL=http://127.0.0.1:9129.

Vendor API (Google's shape):
    POST /mp/collect?measurement_id=G-…&api_secret=…         -> 204, the event is recorded
    POST /debug/mp/collect?measurement_id=G-…&api_secret=…   -> 200 {"validationMessages": [...]}, also recorded

Validation (both endpoints record it; only /debug returns it): measurement_id and api_secret present; body a JSON
object with client_id (or app_instance_id); 1..25 events; names match ^[A-Za-z][A-Za-z0-9_]{0,39}$ and do not use
a reserved prefix (ga_, google_, firebase_); at most 25 params per event; a `purchase` needs transaction_id,
value, currency and items.

Modes: ok | 5xx (500) | slow (answer after delaySeconds). Test controls:
    GET /__events[?name=purchase]   one row per event: measurementId, clientId, name, params, debug, valid,
                                    validationMessages (the api_secret is never stored, only "apiSecretPresent")
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import _stubcore as core  # noqa: E402

NAME = "ga-mp"
PORT = 9129
MODES = ("ok", "5xx", "slow")
EVENT_NAME = re.compile(r"^[A-Za-z][A-Za-z0-9_]{0,39}$")
RESERVED = ("ga_", "google_", "firebase_")


def validate(query: dict, body) -> list[dict]:
    msgs = []

    def bad(path, desc, code="VALUE_INVALID"):
        msgs.append({"fieldPath": path, "description": desc, "validationCode": code})

    if not query.get("measurement_id"):
        bad("measurement_id", "measurement_id is required", "VALUE_REQUIRED")
    if not query.get("api_secret"):
        bad("api_secret", "api_secret is required", "VALUE_REQUIRED")
    if not isinstance(body, dict):
        bad("", "body must be a JSON object")
        return msgs
    if not (body.get("client_id") or body.get("app_instance_id")):
        bad("client_id", "client_id is required", "VALUE_REQUIRED")
    events = body.get("events")
    if not isinstance(events, list) or not events:
        bad("events", "events must be a non-empty array", "VALUE_REQUIRED")
        return msgs
    if len(events) > 25:
        bad("events", "at most 25 events per request", "EXCEEDED_MAX_ENTITIES")
    for i, ev in enumerate(events):
        name = ev.get("name") if isinstance(ev, dict) else None
        if not isinstance(name, str) or not EVENT_NAME.match(name):
            bad(f"events[{i}].name", f"invalid event name {name!r}", "NAME_INVALID")
            continue
        if name.lower().startswith(RESERVED):
            bad(f"events[{i}].name", f"event name {name!r} uses a reserved prefix", "NAME_RESERVED")
        params = ev.get("params") or {}
        if not isinstance(params, dict):
            bad(f"events[{i}].params", "params must be an object")
            continue
        if len(params) > 25:
            bad(f"events[{i}].params", "at most 25 params per event", "EXCEEDED_MAX_ENTITIES")
        if name == "purchase":
            for k in ("transaction_id", "value", "currency", "items"):
                if k not in params:
                    bad(f"events[{i}].params.{k}", f"purchase needs {k}", "VALUE_REQUIRED")
            if "value" in params and not isinstance(params["value"], (int, float)):
                bad(f"events[{i}].params.value", "value must be a number")
    return msgs


class GaHandler(core.StubHandler):
    def route(self, p: str, raw: bytes):
        st = self.state
        if self.command != "POST" or p not in ("/mp/collect", "/debug/mp/collect"):
            return self.send(404, b"", "text/plain")
        debug = p.startswith("/debug")
        q = self.query
        body = self.json_body(raw)
        msgs = validate(q, body)
        events = body.get("events") if isinstance(body, dict) and isinstance(body.get("events"), list) else []
        for ev in events or [None]:
            st.record({"measurementId": q.get("measurement_id"), "apiSecretPresent": bool(q.get("api_secret")),
                       "clientId": body.get("client_id") if isinstance(body, dict) else None,
                       "userId": body.get("user_id") if isinstance(body, dict) else None,
                       "name": ev.get("name") if isinstance(ev, dict) else None,
                       "params": ev.get("params") if isinstance(ev, dict) else None,
                       "debug": debug, "valid": not msgs, "validationMessages": msgs, "mode": st.mode})
        names = ",".join(str(e.get("name")) for e in events if isinstance(e, dict))
        st.log(f"{'debug ' if debug else ''}collect measurement_id={q.get('measurement_id')} events={names} "
               f"valid={not msgs}")
        self.apply_delay()
        if st.mode == "5xx":
            return self.send(500, b"", "text/plain")
        if debug:
            return self.send(200, {"validationMessages": msgs})
        return self.send(204)

    def control(self, p: str, raw: bytes):
        if p == "/__events" and self.command == "GET":
            name = self.query.get("name")
            with self.state.lock:
                rows = [r for r in self.state.requests if not name or r.get("name") == name]
            return self.send(200, rows)
        return super().control(p, raw)


def state() -> core.StubState:
    return core.StubState(NAME, MODES, {"delaySeconds": 8})


def serve(host: str = "127.0.0.1", port: int = PORT, log_directory: str | None = None):
    st = state()
    return core.make_server(GaHandler, st, host, port, log_directory), st


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    core.common_args(ap, PORT)
    args = ap.parse_args(argv)
    srv, st = serve(args.host, args.port, args.log_dir)
    return core.run_forever(srv, st, args.mode)


if __name__ == "__main__":
    sys.exit(main())
