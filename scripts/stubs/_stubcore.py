"""Shared plumbing for the vendor stub servers (QA1-I). Standard library only.

Every stub:
  * listens on 127.0.0.1:<its port> (Razorpay 9109, SMS 9119, GA Measurement Protocol 9129);
  * answers its vendor's API shape, plus control endpoints under /__:
        GET  /__health                 {"stub": name, "mode": ...}
        GET  /__mode                   current mode and options
        POST /__mode   {"mode": "...", "delaySeconds": 8, ...}   switch at runtime (400 for an unknown mode)
        GET  /__requests               what the stub received (secrets never stored)
        POST /__reset                  forget everything, mode back to "ok"
  * logs one line per request to <log dir>/<name>.log with phone numbers masked and no secret, key or token.

The log directory is --log-dir, else $NIVAS_STUB_LOG_DIR, else $NIVAS_RUN_DIR/stubs, else <tmp>/nivas-run/stubs.
"""

from __future__ import annotations

import argparse
import base64
import ipaddress
import json
import os
import re
import sys
import tempfile
import threading
import time
import urllib.parse
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PHONE_RUN = re.compile(r"(?<!\d)(\+?\d[\d -]{8,}\d)(?!\d)")


def mask_phone(text: str) -> str:
    """Keep the last 4 digits of anything that looks like a phone number."""

    def _m(m: re.Match) -> str:
        digits = re.sub(r"\D", "", m.group(1))
        if len(digits) < 10:
            return m.group(1)
        return ("+" if m.group(1).startswith("+") else "") + "X" * (len(digits) - 4) + digits[-4:]

    return PHONE_RUN.sub(_m, text)


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def log_dir(explicit: str | None = None) -> Path:
    if explicit:
        d = Path(explicit)
    elif os.environ.get("NIVAS_STUB_LOG_DIR"):
        d = Path(os.environ["NIVAS_STUB_LOG_DIR"])
    elif os.environ.get("NIVAS_RUN_DIR"):
        d = Path(os.environ["NIVAS_RUN_DIR"]) / "stubs"
    else:
        d = Path(tempfile.gettempdir()) / "nivas-run" / "stubs"
    d.mkdir(parents=True, exist_ok=True)
    return d


class StubState:
    """Mode, options and recorded requests; shared by all handler threads."""

    def __init__(self, name: str, modes: tuple[str, ...], defaults: dict | None = None):
        self.name = name
        self.modes = modes
        self.defaults = dict(defaults or {})
        self.lock = threading.RLock()
        self.mode = "ok"
        self.options = dict(self.defaults)
        self.requests: list[dict] = []
        self.data: dict = {}
        self.log_path: Path | None = None

    def reset(self) -> None:
        with self.lock:
            self.mode = "ok"
            self.options = dict(self.defaults)
            self.requests.clear()
            self.data.clear()

    def set_mode(self, body: dict) -> str | None:
        mode = body.get("mode", self.mode)
        if mode not in self.modes:
            return f"unknown mode {mode!r}; modes: {', '.join(self.modes)}"
        with self.lock:
            self.mode = mode
            for k, v in body.items():
                if k != "mode":
                    self.options[k] = v
        return None

    def record(self, entry: dict) -> None:
        with self.lock:
            entry.setdefault("at", now_iso())
            self.requests.append(entry)

    def log(self, line: str) -> None:
        line = mask_phone(line)
        if self.log_path is None:
            return
        with self.lock, open(self.log_path, "a", encoding="utf-8") as f:
            f.write(f"{now_iso()} {self.name} {line}\n")


class StubHandler(BaseHTTPRequestHandler):
    """Base handler: parses the request, serves /__ control endpoints, delegates the rest to route()."""

    server_version = "nivas-stub/1"
    protocol_version = "HTTP/1.1"
    state: StubState  # set by serve()

    # --- helpers
    def log_message(self, fmt, *args):  # silence the default stderr access log
        return

    @property
    def path_only(self) -> str:
        return urllib.parse.urlsplit(self.path).path

    @property
    def query(self) -> dict[str, str]:
        return {k: v[-1] for k, v in urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query,
                                                            keep_blank_values=True).items()}

    def read_body(self) -> bytes:
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def json_body(self, raw: bytes):
        try:
            return json.loads(raw.decode("utf-8")) if raw.strip() else {}
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None

    def basic_auth(self) -> tuple[str, str] | None:
        h = self.headers.get("Authorization") or ""
        if not h.lower().startswith("basic "):
            return None
        try:
            user, _, pw = base64.b64decode(h[6:].strip()).decode("utf-8").partition(":")
        except (ValueError, UnicodeDecodeError):
            return None
        return user, pw

    def send(self, status: int, body=None, content_type: str = "application/json", headers: dict | None = None):
        if body is None:
            data = b""
        elif isinstance(body, (bytes, bytearray)):
            data = bytes(body)
        elif isinstance(body, str):
            data = body.encode("utf-8")
        else:
            data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        if data or status not in (204, 304):
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if data and self.command != "HEAD":
            self.wfile.write(data)
        self.state.log(f"{self.command} {self.redacted_path()} -> {status}")

    def redacted_path(self) -> str:
        parts = urllib.parse.urlsplit(self.path)
        q = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
        q = [(k, "***" if re.search(r"^t$|secret|token|key", k, re.I) else v) for k, v in q]
        return parts.path + (("?" + urllib.parse.urlencode(q)) if q else "")

    def apply_delay(self) -> None:
        if self.state.mode == "slow":
            time.sleep(float(self.state.options.get("delaySeconds", 8)))

    # --- dispatch
    def _dispatch(self):
        raw = self.read_body() if self.command in ("POST", "PUT", "PATCH", "DELETE") else b""
        p = self.path_only
        if p.startswith("/__"):
            return self.control(p, raw)
        return self.route(p, raw)

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = lambda self: self._dispatch()

    def control(self, p: str, raw: bytes):
        st = self.state
        if p == "/__health" and self.command == "GET":
            return self.send(200, {"stub": st.name, "mode": st.mode})
        if p == "/__mode" and self.command == "GET":
            return self.send(200, {"mode": st.mode, "modes": list(st.modes), "options": st.options})
        if p == "/__mode" and self.command == "POST":
            body = self.json_body(raw)
            if not isinstance(body, dict):
                return self.send(400, {"error": "body must be a JSON object"})
            err = st.set_mode(body)
            if err:
                return self.send(400, {"error": err})
            st.log(f"mode -> {st.mode} {json.dumps({k: v for k, v in st.options.items()})}")
            return self.send(200, {"mode": st.mode, "options": st.options})
        if p == "/__requests" and self.command == "GET":
            with st.lock:
                return self.send(200, list(st.requests))
        if p == "/__reset" and self.command == "POST":
            st.reset()
            return self.send(204)
        return self.extra_control(p, raw)

    def extra_control(self, p: str, raw: bytes):
        return self.send(404, {"error": f"no control endpoint {p}"})

    def route(self, p: str, raw: bytes):  # pragma: no cover - overridden
        return self.send(404, {"error": "not found"})


def make_server(handler_cls: type[StubHandler], state: StubState, host: str, port: int,
                log_directory: str | None = None) -> ThreadingHTTPServer:
    state.log_path = log_dir(log_directory) / f"{state.name}.log"
    cls = type(handler_cls.__name__, (handler_cls,), {"state": state})
    srv = ThreadingHTTPServer((host, port), cls)
    srv.daemon_threads = True
    return srv


def start_in_thread(srv: ThreadingHTTPServer) -> threading.Thread:
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    return t


LOOPBACK = {"127.0.0.1", "::1", "localhost"}


def default_host() -> str:
    """$NIVAS_STUB_HOST, else loopback. Services in compose reach the host through host.docker.internal."""
    return os.environ.get("NIVAS_STUB_HOST") or "127.0.0.1"


def warn_if_exposed(host: str) -> None:
    """The stubs have no auth: /__requests returns SMS bodies with codes and /__callback posts to any URL."""
    try:
        loopback = host in LOOPBACK or ipaddress.ip_address(host).is_loopback
    except ValueError:
        loopback = False
    if not loopback:
        print(f"WARNING: stubs bound to {host}, not loopback. They have no authentication; keep this address "
              "firewalled to the local machine and the compose network, never reachable from outside.",
              file=sys.stderr, flush=True)


def common_args(ap: argparse.ArgumentParser, default_port: int) -> None:
    ap.add_argument("--host", default=default_host(),
                    help="bind address (default $NIVAS_STUB_HOST, else 127.0.0.1); see the README before changing")
    ap.add_argument("--port", type=int, default=default_port, help=f"default {default_port}; 0 picks a free port")
    ap.add_argument("--log-dir", help="default $NIVAS_STUB_LOG_DIR, else $NIVAS_RUN_DIR/stubs")
    ap.add_argument("--mode", default="ok", help="starting mode")


def run_forever(srv: ThreadingHTTPServer, state: StubState, mode: str) -> int:
    err = state.set_mode({"mode": mode})
    if err:
        print(err, file=sys.stderr)
        return 2
    host, port = srv.server_address[:2]
    warn_if_exposed(host)
    print(f"{state.name} stub on http://{host}:{port} (mode {state.mode}); log {state.log_path}", flush=True)
    state.log(f"started on {host}:{port}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        state.log("stopped")
        srv.server_close()
    return 0
