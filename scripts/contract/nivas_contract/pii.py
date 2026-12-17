"""Privacy and number-format scans over raw API bodies.

- ``pii_findings(obj)``: Indian mobile numbers and email addresses anywhere in a
  parsed JSON value (keys and string values; URLs are skipped for the email rule
  only, because image names like ``photo@2x.jpg`` look like addresses). The
  phone rules are the ones in test-strategy §2.3 (ten digits in a row, with or without +91/91, and the
  formatted forms with one space or hyphen between groups: "+91 98765 43210", "98765-43210").
- ``exponent_numbers(raw)``: numbers written with an exponent (``1.54E+7``);
  §3.0.1 says money is a plain JSON number.
"""

from __future__ import annotations

import re

PHONE_PATTERNS = (
    re.compile(r"\+?91[ -]?[6-9]\d{9}(?!\d)"),
    re.compile(r"(?<![\w.+-])[6-9]\d{9}(?!\w)"),
    # Formatted numbers: one optional space or hyphen between groups, as in our own display format
    # "+91 98765 43210" and "98765-43210" (review Q1-W0-1).
    re.compile(r"(?<![\w.+-])(?:\+?91[ -]?)?[6-9]\d{4}[ -]?\d{5}(?!\w)"),
)
EMAIL_PATTERN = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}")
_STRING = re.compile(r'"(?:\\.|[^"\\])*"')
_EXPONENT = re.compile(r"(?<![\w.])-?\d+(\.\d+)?[eE][+-]?\d+")
_MONEY_KEYS = ("price", "amount", "median", "min", "max", "p10", "p90", "deposit", "maintenance")


def pii_findings(value, path: str = "$") -> list[str]:
    out: list[str] = []
    _walk(value, path, out)
    return out


def _scan_str(s: str, path: str, out: list[str]) -> None:
    for pat in PHONE_PATTERNS:
        m = pat.search(s)
        if m:
            out.append(f"{path}: phone-like value {_mask(m.group(0))}")
            break
    if not s.lower().startswith(("http://", "https://")):
        m = EMAIL_PATTERN.search(s)
        if m:
            out.append(f"{path}: email-like value {_mask(m.group(0))}")


def _walk(v, path, out):
    if isinstance(v, dict):
        for k, x in v.items():
            _scan_str(str(k), f"{path}<key {k}>", out)
            if isinstance(x, int) and not isinstance(x, bool) and (
                    6_000_000_000 <= x <= 9_999_999_999 or 916_000_000_000 <= x <= 919_999_999_999):
                if not any(m in str(k).lower() for m in _MONEY_KEYS):
                    out.append(f"{path}.{k}: phone-like number {_mask(str(x))}")
            _walk(x, f"{path}.{k}", out)
    elif isinstance(v, list):
        for i, x in enumerate(v):
            _walk(x, f"{path}[{i}]", out)
    elif isinstance(v, str):
        _scan_str(v, path, out)


def exponent_numbers(raw: str) -> list[str]:
    stripped = _STRING.sub('""', raw)
    return [m.group(0) for m in _EXPONENT.finditer(stripped)][:5]


def _mask(s: str) -> str:
    """Never echo personal data into reports: keep the first 3 and last 2 characters."""
    if len(s) <= 6:
        return "*" * len(s)
    return s[:3] + "*" * (len(s) - 5) + s[-2:]
