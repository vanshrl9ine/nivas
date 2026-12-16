"""Signed tokens, format v1 (backlog §3.0.3, tech-design §A3.4).

    v1.<b64url(payload JSON)>.<b64url(HMAC-SHA256(secret, "v1." + b64url(payload JSON)))>

base64url without padding. Every payload has ``u`` (purpose) and ``exp`` (epoch
seconds). Secrets come from the environment; for local fixtures the dev
defaults below are used (they contain ``dev-only`` so the production guard
refuses them). ``scripts/env.sh`` is also read if it exports the variable, so
the fixtures follow whatever value be1 mirrors there. No production secret is
ever stored here.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import re
import time
from pathlib import Path

PURPOSES = {
    "promo": "NIVAS_PROMOTION_TOKEN_SECRET",
    "unsub": "NIVAS_UNSUBSCRIBE_TOKEN_SECRET",
    "smscb": "NIVAS_SMS_CALLBACK_SECRET",
    "leadverify": "NIVAS_LEAD_VERIFY_SECRET",
}
# The built-in development secrets, as SignedTokens.devSecret(purpose) in nivas-commons (DEC-21).
DEV_DEFAULTS = {p: f"dev-only-{p}-token-secret-change-me-0123456789" for p in PURPOSES}
TTL_SECONDS = {
    ("promo", "WEB"): 24 * 3600,
    ("promo", "INAPP"): 30 * 24 * 3600,  # DEC-59: like EMAIL; WEB stays 24 h
    ("promo", "EMAIL"): 30 * 24 * 3600,
    ("unsub", None): 180 * 24 * 3600,
    ("smscb", None): 7 * 24 * 3600,
    ("leadverify", None): 30 * 24 * 3600,
}
_ENV_SH = Path(__file__).resolve().parents[2] / "env.sh"


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64url_decode(s: str) -> bytes:
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


def secret_for(purpose: str) -> str:
    env = PURPOSES[purpose]
    if os.environ.get(env):
        return os.environ[env]
    try:
        m = re.search(rf"^\s*export\s+{env}=['\"]?([^'\"\n]+)", _ENV_SH.read_text(), re.M)
        if m:
            return m.group(1)
    except OSError:
        pass
    return DEV_DEFAULTS[purpose]


def sign(purpose: str, claims: dict, ttl_seconds: int | None = None, iat: int | None = None,
         secret: str | None = None) -> str:
    iat = int(time.time()) if iat is None else iat
    if ttl_seconds is None:
        ttl_seconds = TTL_SECONDS.get((purpose, claims.get("c")), TTL_SECONDS.get((purpose, None), 3600))
    payload = {"u": purpose, **claims, "iat": iat, "exp": iat + ttl_seconds}
    body = b64url(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    mac = hmac.new((secret or secret_for(purpose)).encode("utf-8"), f"v1.{body}".encode("ascii"), hashlib.sha256)
    return f"v1.{body}.{b64url(mac.digest())}"


def decode(token: str) -> dict | None:
    """Payload without verifying (for shape checks). None if not a v1 token."""
    parts = token.split(".")
    if len(parts) != 3 or parts[0] != "v1":
        return None
    try:
        return json.loads(b64url_decode(parts[1]))
    except (ValueError, json.JSONDecodeError):
        return None


def verify(purpose: str, token: str, secret: str | None = None, now: int | None = None,
           check_expiry: bool = True) -> dict | None:
    parts = token.split(".")
    if len(parts) != 3 or parts[0] != "v1":
        return None
    mac = hmac.new((secret or secret_for(purpose)).encode("utf-8"), f"v1.{parts[1]}".encode("ascii"), hashlib.sha256)
    try:
        if not hmac.compare_digest(b64url(mac.digest()), parts[2]):
            return None
    except TypeError:
        return None
    payload = decode(token)
    if not isinstance(payload, dict) or payload.get("u") != purpose:
        return None
    if check_expiry and (int(time.time()) if now is None else now) >= payload.get("exp", 0):  # expired at exp
        return None
    return payload
