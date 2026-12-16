"""A small JSON shape checker (standard library only).

Shapes are plain Python objects; ``validate(shape, value)`` returns a list of
error strings (empty when the value matches). Objects are open by default:
extra keys are allowed unless the shape is ``closed``; keys listed in
``forbid`` must never appear (used for privacy rules such as "no owner id").

``required_paths(shape, value)`` lists every required key that is present in a
value, so tests can delete each one and prove the shape notices.
"""

from __future__ import annotations

import copy
import re
from typing import Any as _Any, Iterator

# ---------------------------------------------------------------- patterns
SLUG_RE = r"^[a-z0-9]+(-[a-z0-9]+)*$"
REF_RE = r"^[0-9abcdefghjkmnpqrstvwxyz]{8}$"
UUID_RE = r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
DATE_RE = r"^\d{4}-\d{2}-\d{2}$"
DATETIME_RE = r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?(Z|[+-]\d{2}:\d{2})$"
TOKEN_RE = r"^v1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$"
HTTPS_URL_RE = r"^https?://[^\s]+$"
E164_IN_RE = r"^\+91[6-9]\d{9}$"


class Shape:
    """Base class. Subclasses implement ``_check``."""

    def check(self, value: _Any, path: str, errs: list[str]) -> None:
        self._check(value, path, errs)

    def _check(self, value: _Any, path: str, errs: list[str]) -> None:  # pragma: no cover
        raise NotImplementedError

    def describe(self) -> str:
        return type(self).__name__


class Any(Shape):
    def _check(self, value, path, errs):
        return None


class Null(Shape):
    def _check(self, value, path, errs):
        if value is not None:
            errs.append(f"{path}: expected null, got {_tn(value)}")


class Bool(Shape):
    def _check(self, value, path, errs):
        if not isinstance(value, bool):
            errs.append(f"{path}: expected boolean, got {_tn(value)}")


class Int(Shape):
    def __init__(self, min: int | None = None, max: int | None = None):
        self.min, self.max = min, max

    def _check(self, value, path, errs):
        if isinstance(value, bool) or not isinstance(value, int):
            # 3.0 is accepted as an integer only if it is integral (JSON has one number type)
            if isinstance(value, float) and value.is_integer():
                value = int(value)
            else:
                errs.append(f"{path}: expected integer, got {_tn(value)}")
                return
        if self.min is not None and value < self.min:
            errs.append(f"{path}: {value} < minimum {self.min}")
        if self.max is not None and value > self.max:
            errs.append(f"{path}: {value} > maximum {self.max}")


class Num(Shape):
    def __init__(self, min: float | None = None, max: float | None = None):
        self.min, self.max = min, max

    def _check(self, value, path, errs):
        if isinstance(value, bool) or not isinstance(value, (int, float)):
            errs.append(f"{path}: expected number, got {_tn(value)}")
            return
        if self.min is not None and value < self.min:
            errs.append(f"{path}: {value} < minimum {self.min}")
        if self.max is not None and value > self.max:
            errs.append(f"{path}: {value} > maximum {self.max}")


class Str(Shape):
    def __init__(self, pattern: str | None = None, enum: list[str] | tuple[str, ...] | None = None,
                 min_len: int | None = None, max_len: int | None = None):
        self.pattern = re.compile(pattern) if pattern else None
        self.enum = tuple(enum) if enum else None
        self.min_len, self.max_len = min_len, max_len

    def _check(self, value, path, errs):
        if not isinstance(value, str):
            errs.append(f"{path}: expected string, got {_tn(value)}")
            return
        if self.enum is not None and value not in self.enum:
            errs.append(f"{path}: {value!r} not one of {list(self.enum)}")
        if self.pattern is not None and not self.pattern.search(value):
            errs.append(f"{path}: {value!r} does not match {self.pattern.pattern}")
        if self.min_len is not None and len(value) < self.min_len:
            errs.append(f"{path}: shorter than {self.min_len}")
        if self.max_len is not None and len(value) > self.max_len:
            errs.append(f"{path}: longer than {self.max_len}")


class Const(Shape):
    def __init__(self, value):
        self.value = value

    def _check(self, value, path, errs):
        if value != self.value or type(value) is not type(self.value):
            errs.append(f"{path}: expected {self.value!r}, got {value!r}")


class Nullable(Shape):
    def __init__(self, inner: Shape):
        self.inner = inner

    def _check(self, value, path, errs):
        if value is None:
            return
        self.inner.check(value, path, errs)


class Arr(Shape):
    def __init__(self, item: Shape, min_items: int = 0, max_items: int | None = None):
        self.item, self.min_items, self.max_items = item, min_items, max_items

    def _check(self, value, path, errs):
        if not isinstance(value, list):
            errs.append(f"{path}: expected array, got {_tn(value)}")
            return
        if len(value) < self.min_items:
            errs.append(f"{path}: {len(value)} items < minimum {self.min_items}")
        if self.max_items is not None and len(value) > self.max_items:
            errs.append(f"{path}: {len(value)} items > maximum {self.max_items}")
        for i, v in enumerate(value):
            self.item.check(v, f"{path}[{i}]", errs)


class Obj(Shape):
    def __init__(self, required: dict | None = None, optional: dict | None = None,
                 closed: bool = False, forbid: tuple[str, ...] | list[str] = ()):
        self.required = dict(required or {})
        self.optional = dict(optional or {})
        self.closed = closed
        self.forbid = tuple(forbid)

    def _check(self, value, path, errs):
        if not isinstance(value, dict):
            errs.append(f"{path}: expected object, got {_tn(value)}")
            return
        for k, s in self.required.items():
            if k not in value:
                errs.append(f"{path}.{k}: missing required key")
            else:
                s.check(value[k], f"{path}.{k}", errs)
        for k, s in self.optional.items():
            if k in value:
                s.check(value[k], f"{path}.{k}", errs)
        for k in self.forbid:
            if k in value:
                errs.append(f"{path}.{k}: key must not be present")
        if self.closed:
            for k in value:
                if k not in self.required and k not in self.optional:
                    errs.append(f"{path}.{k}: unexpected key")

    def extend(self, required: dict | None = None, optional: dict | None = None,
               forbid: tuple[str, ...] = (), closed: bool | None = None) -> "Obj":
        r = dict(self.required)
        r.update(required or {})
        o = dict(self.optional)
        o.update(optional or {})
        for k in list(o):
            if k in r:
                del o[k]
        return Obj(r, o, self.closed if closed is None else closed, tuple(self.forbid) + tuple(forbid))


class MapOf(Shape):
    """An object used as a map: every key matches ``key_pattern``, every value ``value``."""

    def __init__(self, value: Shape, key_pattern: str | None = None, max_keys: int | None = None):
        self.value = value
        self.key_pattern = re.compile(key_pattern) if key_pattern else None
        self.max_keys = max_keys

    def _check(self, value, path, errs):
        if not isinstance(value, dict):
            errs.append(f"{path}: expected object, got {_tn(value)}")
            return
        if self.max_keys is not None and len(value) > self.max_keys:
            errs.append(f"{path}: {len(value)} keys > maximum {self.max_keys}")
        for k, v in value.items():
            if self.key_pattern and not self.key_pattern.search(k):
                errs.append(f"{path}: key {k!r} does not match {self.key_pattern.pattern}")
            self.value.check(v, f"{path}.{k}", errs)


class OneOf(Shape):
    """Matches if exactly one alternative matches (alternatives must be distinguishable)."""

    def __init__(self, *alternatives: Shape):
        self.alternatives = alternatives

    def match(self, value) -> list[Shape]:
        ok = []
        for alt in self.alternatives:
            e: list[str] = []
            alt.check(value, "$", e)
            if not e:
                ok.append(alt)
        return ok

    def _check(self, value, path, errs):
        ok = self.match(value)
        if len(ok) == 1:
            return
        if len(ok) > 1:
            errs.append(f"{path}: matches {len(ok)} alternatives; shapes are ambiguous")
            return
        best: list[str] | None = None
        for alt in self.alternatives:
            e: list[str] = []
            alt.check(value, path, e)
            if best is None or len(e) < len(best):
                best = e
        errs.append(f"{path}: matches no alternative; closest: " + "; ".join((best or [])[:3]))


class Check(Shape):
    """Wrap a shape with an extra predicate ``fn(value) -> str | None`` (error text)."""

    def __init__(self, inner: Shape, fn, name: str = "rule"):
        self.inner, self.fn, self.name = inner, fn, name

    def _check(self, value, path, errs):
        before = len(errs)
        self.inner.check(value, path, errs)
        if len(errs) == before:
            msg = self.fn(value)
            if msg:
                errs.append(f"{path}: {self.name}: {msg}")


# ---------------------------------------------------------------- helpers
def validate(shape: Shape, value: _Any, path: str = "$") -> list[str]:
    errs: list[str] = []
    shape.check(value, path, errs)
    return errs


def _tn(v) -> str:
    if v is None:
        return "null"
    if isinstance(v, bool):
        return "boolean"
    if isinstance(v, (int, float)):
        return "number"
    if isinstance(v, str):
        return "string"
    if isinstance(v, list):
        return "array"
    if isinstance(v, dict):
        return "object"
    return type(v).__name__


def required_paths(shape: Shape, value: _Any, prefix: tuple = ()) -> Iterator[tuple]:
    """Yield the path of every required key present in ``value`` (all depths;
    the first element of each array; the matching alternative of a OneOf)."""
    if isinstance(shape, Check):
        yield from required_paths(shape.inner, value, prefix)
    elif isinstance(shape, Nullable):
        if value is not None:
            yield from required_paths(shape.inner, value, prefix)
    elif isinstance(shape, Arr):
        if isinstance(value, list) and value:
            yield from required_paths(shape.item, value[0], prefix + (0,))
    elif isinstance(shape, MapOf):
        if isinstance(value, dict) and value:
            k = next(iter(value))
            yield from required_paths(shape.value, value[k], prefix + (k,))
    elif isinstance(shape, OneOf):
        ok = shape.match(value)
        if len(ok) == 1:
            yield from required_paths(ok[0], value, prefix)
    elif isinstance(shape, Obj):
        if not isinstance(value, dict):
            return
        for k, s in shape.required.items():
            if k in value:
                yield prefix + (k,)
                yield from required_paths(s, value[k], prefix + (k,))
        for k, s in shape.optional.items():
            if k in value:
                yield from required_paths(s, value[k], prefix + (k,))


def without(value: _Any, path: tuple) -> _Any:
    """Deep copy of ``value`` with the key at ``path`` removed."""
    out = copy.deepcopy(value)
    cur = out
    for p in path[:-1]:
        cur = cur[p]
    del cur[path[-1]]
    return out
