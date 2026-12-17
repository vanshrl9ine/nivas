"""Shapes and fixture helpers shared by every section (backlog §3.0)."""

from __future__ import annotations

from ..schema import (DATE_RE, DATETIME_RE, REF_RE, SLUG_RE, TOKEN_RE, UUID_RE, Arr, Bool, Check, Const, Int,
                      Nullable, Num, Obj, Str)
from ..slugs import listing_slug

# ---------------------------------------------------------------- enums
LISTING_TYPES = ("RENT", "SALE")
PROPERTY_TYPES = ("APARTMENT", "INDEPENDENT_HOUSE", "VILLA", "PLOT", "STUDIO", "PENTHOUSE", "OFFICE", "SHOP")
FURNISHING = ("UNFURNISHED", "SEMI_FURNISHED", "FULLY_FURNISHED")
POSSESSION = ("READY_TO_MOVE", "UNDER_CONSTRUCTION", "NEW_LAUNCH")
STATUSES = ("DRAFT", "PENDING_REVIEW", "ACTIVE", "SOLD", "RENTED", "ARCHIVED", "EXPIRED")
GONE_STATUSES = ("SOLD", "RENTED", "ARCHIVED", "EXPIRED")
FACING = ("NORTH", "NORTH_EAST", "EAST", "SOUTH_EAST", "SOUTH", "SOUTH_WEST", "WEST", "NORTH_WEST")
TENANT_PREF = ("ANY", "FAMILY", "BACHELORS", "COMPANY")
SELLER_TYPES = ("OWNER", "AGENT")
ADDRESS_VISIBILITY = ("PUBLIC", "PRIVATE")
CONTACT_PREFERENCE = ("PHONE_AND_ENQUIRY", "ENQUIRY_ONLY")
SURFACES_SERVABLE = ("SEARCH_TOP", "LOCALITY_TOP", "SEARCH_SIDEBAR", "SIMILAR_RAIL")
SURFACES_ALL = SURFACES_SERVABLE + ("ALERT_EMAIL", "CITY_HOME_HERO", "CITY_HOME_FEATURED", "NATIONAL_HOME_HERO")
CHANNELS = ("WEB", "INAPP", "EMAIL")

# ---------------------------------------------------------------- scalars
UUID = Str(UUID_RE)
REF = Str(REF_RE)
SLUG = Str(SLUG_RE)
DATE = Str(DATE_RE)
DATETIME = Str(DATETIME_RE)
TOKEN = Str(TOKEN_RE, max_len=512)
URL = Str(r"^https?://\S+$")
MONEY = Num(min=0)
TEXT = Str()

# Keys that must never appear in a public (anonymous) payload.
PUBLIC_FORBID = ("owner", "ownerId", "phone", "email", "sellerPhone", "sellerEmail", "ownerPhone")

FIXED_NOW = "2026-12-16T15:00:00Z"
REASONS = {400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found", 409: "Conflict",
           410: "Gone", 413: "Content Too Large", 422: "Unprocessable Content", 429: "Too Many Requests",
           503: "Service Unavailable"}


def problem(code: str, status: int | None = None) -> Obj:
    """§3.0.1 error body. ``code`` is what the web branches on."""
    return Obj(
        required={
            "type": Str(),
            "title": Str(),
            "status": Const(status) if status is not None else Int(min=400, max=599),
            "detail": Str(),
            "code": Const(code),
            "timestamp": DATETIME,
        },
        optional={"errors": Arr(FIELD_ERROR, min_items=1)},
    )


FIELD_ERROR = Obj(required={"field": Str(), "code": Str(r"^[a-z][a-z0-9_]*$"), "message": Str()})


def field_problem(field_codes: list[tuple[str, str]]) -> Check:
    """400 validation_failed whose errors[] contains every (field, code)."""

    def rule(v):
        got = {(e.get("field"), e.get("code")) for e in v.get("errors", []) if isinstance(e, dict)}
        missing = [fc for fc in field_codes if fc not in got]
        return f"errors[] lacks {missing}" if missing else None

    base = problem("validation_failed", 400).extend(required={"errors": Arr(FIELD_ERROR, min_items=1)})
    return Check(base, rule, "field errors")


def problem_body(status: int, code: str, detail: str, errors: list[dict] | None = None, **extra) -> dict:
    body = {"type": "about:blank", "title": REASONS.get(status, "Error"), "status": status,
            "detail": detail, "code": code, "timestamp": FIXED_NOW}
    if errors:
        body["errors"] = errors
    body.update(extra)
    return body


# ---------------------------------------------------------------- listing card
def _slug_rule(v):
    try:
        want = listing_slug(v["propertyType"], v["listingType"], v.get("bedrooms"), v.get("localityUrlSlug"),
                            v["citySlug"])
    except KeyError as e:
        return f"cannot compute slug: unknown {e}"
    return None if v.get("slug") == want else f"slug {v.get('slug')!r} != computed {want!r} (§3.2 rule)"


def _not_verified(v):
    return None if v.get("verified") is False else "verified must be false after DEC-05 (BE1-09 reset)"


PROMOTION_META = Obj(required={
    "surface": Str(enum=SURFACES_ALL),
    "position": Int(min=1),
    "creativeSlot": Str(r"^[a-z_]+_\d+$"),
    "placementId": UUID,
    "impressionToken": TOKEN,
})

_SUMMARY = Obj(
    required={
        "id": UUID, "ref": REF, "slug": SLUG, "title": TEXT,
        "citySlug": SLUG, "city": TEXT,
        "localitySlug": Nullable(SLUG), "localityUrlSlug": Nullable(SLUG), "localityName": Nullable(TEXT),
        "sellerType": Str(enum=SELLER_TYPES),
        "listingType": Str(enum=LISTING_TYPES), "propertyType": Str(enum=PROPERTY_TYPES),
        "bedrooms": Nullable(Int(min=0)), "price": MONEY,
        "coverImageUrl": Nullable(URL), "verified": Bool(),
    },
    optional={
        "carpetAreaSqft": Nullable(Int(min=0)), "areaSqft": Nullable(Int(min=0)),
        "furnishing": Nullable(Str(enum=FURNISHING)), "viewCount": Int(min=0),
        "publishedAt": Nullable(DATETIME), "pricePerSqft": Nullable(Num(min=0)), "bathrooms": Nullable(Int(min=0)),
        "latitude": Nullable(Num(-90, 90)), "longitude": Nullable(Num(-180, 180)),
        "possessionStatus": Nullable(Str(enum=POSSESSION)), "priceDropPercent": Nullable(Num()),
        "imageCount": Int(min=0), "distanceKm": Nullable(Num(min=0)), "score": Nullable(Num()),
        "promotion": PROMOTION_META,
    },
    forbid=PUBLIC_FORBID,
)
PROPERTY_SUMMARY = Check(Check(_SUMMARY, _slug_rule, "slug"), _not_verified, "DEC-05")


def summary(id, ref, title, city_slug, city, locality_slug, locality_url_slug, locality_name, seller_type,
            listing_type, property_type, bedrooms, price, carpet=None, cover="https://img.nivas.example/m/1/640.jpg",
            published="2026-12-10T09:00:00Z", **extra) -> dict:
    """Build a PropertySummary fixture whose slug follows the §3.2 rule."""
    d = {
        "id": id, "ref": ref,
        "slug": listing_slug(property_type, listing_type, bedrooms, locality_url_slug, city_slug),
        "title": title, "citySlug": city_slug, "city": city,
        "localitySlug": locality_slug, "localityUrlSlug": locality_url_slug, "localityName": locality_name,
        "sellerType": seller_type, "listingType": listing_type, "propertyType": property_type,
        "bedrooms": bedrooms, "price": price, "carpetAreaSqft": carpet,
        "furnishing": None if property_type in ("PLOT", "OFFICE", "SHOP") else "SEMI_FURNISHED",
        "coverImageUrl": cover, "verified": False, "viewCount": 0, "publishedAt": published,
    }
    d.update(extra)
    return d


# ---------------------------------------------------------------- fixture builder
def fx(shape: str, status: int, body, *, method: str = "GET", path: str, query: dict | None = None,
       req: dict | None = None, req_headers: dict | None = None, headers: dict | None = None,
       auth: str | None = None, private: bool = False, state: str | None = None, notes: str | None = None,
       absent: list | None = None, scenario: str | None = None) -> dict:
    """One fixture: a request the mock should match and the response it serves.

    ``auth``: None (anonymous), "U", "S", "A", "owner", "service", "edge".
    ``private``: the body may carry personal data meant for its reader (e.g. a reveal),
    so the anonymous no-PII scan does not apply.
    ``absent``: query parameters that must NOT be in the request for this fixture to match.
    ``scenario``: an alternative outcome for a request another fixture already answers; a mock
    serves it only when that scenario is switched on (qa2's ``POST /__scenario``).
    """
    request = {"method": method, "path": path}
    if query:
        request["query"] = query
    if req is not None:
        request["body"] = req
    if req_headers:
        request["headers"] = req_headers
    if auth:
        request["auth"] = auth
    if absent:
        request["absent"] = list(absent)
    resp_headers = {"Content-Type": "application/problem+json" if status >= 400 and isinstance(body, dict)
                    and "code" in body and "type" in body else "application/json"}
    if body is None:
        resp_headers = {}
    resp_headers.update(headers or {})
    out = {"shape": shape, "request": request,
           "response": {"status": status, "headers": resp_headers, "body": body}}
    if private:
        out["private"] = True
    if state:
        out["state"] = state
    if scenario:
        out["scenario"] = scenario
    if notes:
        out["notes"] = notes
    return out


def err(shape_code: str, status: int, detail: str, *, path: str, method: str = "GET", query=None, req=None,
        auth=None, headers=None, state=None, notes=None, errors=None, absent=None, scenario=None, **extra) -> dict:
    """Problem fixture whose shape name is ``problem:<code>:<status>``."""
    return fx(f"problem:{shape_code}:{status}", status, problem_body(status, shape_code, detail, errors, **extra),
              method=method, path=path, query=query, req=req, auth=auth, headers=headers, state=state, notes=notes,
              absent=absent, scenario=scenario)


UNKNOWN_SLUG = "zz-nowhere"  # an unknown city/locality used by fixtures and live checks alike
ZERO_ID = "00000000-0000-4000-8000-000000000000"  # an unknown listing/order/placement id


NO_STORE = {"Cache-Control": "private, no-store"}


FIXED_IAT = 1797433200  # 2026-12-16T15:00:00Z; fixtures are deterministic


def promo_token(placement_id: str, surface: str, listing_id: str, scope: str, position: int, channel: str = "WEB",
                iat: int = FIXED_IAT, ttl: int | None = None, secret: str | None = None) -> str:
    """A promo token as search-service issues it (§3.0.3 payload, no seller or viewer data)."""
    from .. import tokens
    return tokens.sign("promo", {"p": placement_id, "s": surface, "l": listing_id, "k": scope, "n": position,
                                 "c": channel}, ttl_seconds=ttl, iat=iat, secret=secret)
