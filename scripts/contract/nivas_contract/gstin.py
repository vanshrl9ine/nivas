"""GSTIN format and checksum (the public mod-36 rule), as an oracle for §3.14 billing details (T-26)."""

from __future__ import annotations

import re

_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
_FORMAT = re.compile(r"^\d{2}[A-Z]{5}\d{4}[A-Z][1-9A-Z]Z[0-9A-Z]$")


def check_char(first14: str) -> str:
    total = 0
    for i, c in enumerate(first14):
        product = _CHARS.index(c) * (1 if i % 2 == 0 else 2)
        total += product // 36 + product % 36
    return _CHARS[(36 - total % 36) % 36]


def is_valid(gstin: str) -> bool:
    return bool(_FORMAT.match(gstin or "")) and check_char(gstin[:14]) == gstin[14]


def state_code(gstin: str) -> str:
    return gstin[:2]
