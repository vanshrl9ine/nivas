"""Minimal HTTP client for contract checks (urllib; redirects are never followed)."""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: D401
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


class Headers:
    """Case-insensitive, multi-value view of response headers."""

    def __init__(self, pairs: list[tuple[str, str]]):
        self._pairs = pairs

    def get(self, name: str, default: str | None = None) -> str | None:
        vals = self.get_all(name)
        return ", ".join(vals) if vals else default

    def get_all(self, name: str) -> list[str]:
        n = name.lower()
        return [v for k, v in self._pairs if k.lower() == n]

    def items(self):
        return list(self._pairs)


@dataclass
class Response:
    method: str
    url: str
    status: int
    headers: Headers
    raw: str
    elapsed_ms: float
    _json: object = field(default=None, repr=False)
    _parsed: bool = field(default=False, repr=False)

    @property
    def json(self):
        if not self._parsed:
            self._parsed = True
            try:
                self._json = json.loads(self.raw) if self.raw.strip() else None
            except json.JSONDecodeError:
                self._json = None
        return self._json

    @property
    def text(self) -> str:
        """The body as text (the UAT scripts read it as ``r.text``)."""
        return self.raw

    @property
    def content_type(self) -> str:
        return (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()

    def short(self) -> str:
        body = self.raw.strip().replace("\n", " ")
        return f"{self.method} {self.url} -> {self.status} {body[:160]}"


class Client:
    def __init__(self, base_url: str, timeout: float = 15.0, user_agent: str = "nivas-contract-check/1"):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.user_agent = user_agent
        self.log: list[Response] = []

    def url(self, path: str, query: dict | None = None) -> str:
        if not path.startswith("/"):
            path = "/" + path
        u = self.base_url + path
        if query:
            q = urllib.parse.urlencode({k: v for k, v in query.items() if v is not None}, doseq=True)
            u += ("&" if "?" in u else "?") + q
        return u

    def request(self, method: str, path: str, query: dict | None = None, body=None,
                headers: dict | None = None, form: dict | None = None) -> Response:
        url = self.url(path, query)
        h = {"Accept": "application/json", "User-Agent": self.user_agent}
        data = None
        if form is not None:
            data = urllib.parse.urlencode(form).encode()
            h["Content-Type"] = "application/x-www-form-urlencoded"
        elif body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        h.update(headers or {})
        req = urllib.request.Request(url, data=data, method=method, headers=h)
        t0 = time.monotonic()
        try:
            with _OPENER.open(req, timeout=self.timeout) as r:
                status, hdrs, raw = r.status, list(r.headers.items()), r.read()
        except urllib.error.HTTPError as e:
            status, hdrs, raw = e.code, list(e.headers.items()) if e.headers else [], e.read() or b""
        except (urllib.error.URLError, TimeoutError, ConnectionError) as e:
            raise ConnectionError(f"{method} {url}: {e}") from e
        resp = Response(method, url, status, Headers(hdrs), raw.decode("utf-8", "replace"),
                        (time.monotonic() - t0) * 1000)
        self.log.append(resp)
        return resp
