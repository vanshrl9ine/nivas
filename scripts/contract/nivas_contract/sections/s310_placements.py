"""§3.10 Promoted serving (search-service, be2, BE2-15; monetization BE2-14) and
§3.11 counting and attribution (analytics-service, be2, BE2-16)."""

from __future__ import annotations

import uuid

from .. import tokens
from ..runner import LiveCheck, dig, NotRun
from ..schema import Arr, Bool, Check, Const, Int, Nullable, Obj, Str
from .common import (DATE, FIXED_IAT, LISTING_TYPES, PROPERTY_SUMMARY, REF, SLUG, TOKEN, UUID, ZERO_ID, err, fx,
                     promo_token)
from .data import LISTINGS, PLACEMENT_IDS, slug_of, summary_of

SECTION = "3.10"
TITLE = "Promoted placements: serving and counting"
FILE = "3.10-placements.json"

PAYLOAD_KEYS = {"u", "p", "s", "l", "k", "n", "c", "iat", "exp"}
# DEC-59: INAPP lives as long as EMAIL; WEB stays 24 h. Attribution is still 24 h from the click (DEC-31).
TTL = {"WEB": 24 * 3600, "INAPP": 30 * 24 * 3600, "EMAIL": 30 * 24 * 3600}


def token_problems(item: dict, token_key: str = "impressionToken", channel: str = "WEB") -> list[str]:
    """Check a promo token against the item it came with (§3.0.3, §A4.7)."""
    out = []
    tok = item.get(token_key)
    payload = tokens.decode(tok) if isinstance(tok, str) else None
    if not isinstance(payload, dict):
        return [f"{token_key} is not a v1 token"]
    extra = set(payload) - PAYLOAD_KEYS
    if extra:
        out.append(f"{token_key} payload carries extra keys {sorted(extra)} (no seller or viewer data allowed)")
    want = {"u": "promo", "p": item.get("placementId"), "s": item.get("surface"),
            "l": (item.get("listing") or {}).get("id"), "n": item.get("position"), "c": channel}
    for k, v in want.items():
        if payload.get(k) != v:
            out.append(f"{token_key} payload {k}={payload.get(k)!r}, expected {v!r}")
    if isinstance(payload.get("exp"), int) and isinstance(payload.get("iat"), int):
        if payload["exp"] - payload["iat"] > TTL[channel]:
            out.append(f"{token_key} lives {payload['exp'] - payload['iat']} s, more than {TTL[channel]} s")
    else:
        out.append(f"{token_key} payload lacks integer iat/exp")
    return out


def _item(surface, slot_prefix, max_pos):
    return Check(Obj(required={
        "surface": Const(surface) if isinstance(surface, str) else Str(enum=surface),
        "position": Int(min=1, max=max_pos), "creativeSlot": Str(rf"^{slot_prefix}_\d+$"),
        "placementId": UUID, "impressionToken": TOKEN, "listing": PROPERTY_SUMMARY,
    }), lambda v: "; ".join(token_problems(v)) or None, "token")


TOP_ITEM = _item(("LOCALITY_TOP", "SEARCH_TOP"), "(locality|search)_top", 3)
SIDEBAR_ITEM = _item("SEARCH_SIDEBAR", "search_sidebar", 1)
RAIL_ITEM = _item("SIMILAR_RAIL", "similar_rail", 2)


def _serve_rules(v):
    ids = [(i.get("listing") or {}).get("id") for i in v.get("top", []) + v.get("sidebar", [])]
    if len(ids) != len(set(ids)):
        return "a listing appears twice across top and sidebar (de-duplication)"
    for i in v.get("top", []) + v.get("sidebar", []) + v.get("rail", []):
        if (i.get("listing") or {}).get("verified") not in (False, None):
            return "promoted card claims verified"
    return None


SERVE = Check(Obj(required={
    "context": Obj(required={"citySlug": Nullable(SLUG), "localitySlug": Nullable(SLUG),
                             "listingType": Nullable(Str(enum=LISTING_TYPES))}),
    "top": Arr(TOP_ITEM, max_items=3), "sidebar": Arr(SIDEBAR_ITEM, max_items=1), "rail": Arr(RAIL_ITEM, max_items=2),
}), _serve_rules, "fill")

INTERNAL_REQ = Obj(required={"surfaces": Arr(Const("ALERT_EMAIL"), min_items=1), "criteria": Obj(),
                             "excludeListingIds": Arr(UUID), "excludeOwnerId": Nullable(UUID)})
ALERT_ITEM = Check(Obj(required={
    "surface": Const("ALERT_EMAIL"), "position": Const(1), "creativeSlot": Str(r"^alert_email_\d+$"),
    "placementId": UUID, "emailToken": TOKEN, "inAppToken": TOKEN, "listing": PROPERTY_SUMMARY}),
    lambda v: "; ".join(token_problems(v, "emailToken", "EMAIL") + token_problems(v, "inAppToken", "INAPP")) or None,
    "tokens")
INTERNAL_RESP = Obj(required={"alert": Arr(ALERT_ITEM, max_items=1)})
LIVE_PLACEMENTS = Obj(required={
    "surface": Str(), "scope": Str(r"^([a-z0-9]+(-[a-z0-9]+)*)?$"), "listingIds": Arr(UUID),
    "placements": Arr(Obj(required={"placementId": UUID, "listingId": UUID, "slotIndex": Int(min=0), "endsOn": DATE})),
    "takenOver": Bool()})
EVENTS_REQ = Obj(required={
    "pageViewId": Str(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"),
    "events": Arr(Obj(required={"token": TOKEN, "type": Str(enum=("IMPRESSION", "CLICK"))}, closed=True),
                  min_items=1, max_items=10)}, closed=True)
CLICK_REQ = Obj(required={"token": TOKEN, "userAgent": Str(), "secFetchUser": Nullable(Str()),
                          "method": Str(enum=("GET", "HEAD"))})
CLICK_LIVE = Obj(required={"state": Const("LIVE"), "ref": REF, "slug": SLUG, "citySlug": SLUG}, closed=True)
CLICK_GONE = Obj(required={"state": Const("GONE"), "citySlug": SLUG}, closed=True)
STATS = Arr(Obj(required={"placementId": UUID, "days": Arr(Obj(required={
    "day": DATE, "impressions": Int(min=0), "clicks": Int(min=0), "leads": Int(min=0), "eligible": Bool()}))}))

SHAPES = {
    "PromotedServe": SERVE,
    "InternalPromotedRequest": INTERNAL_REQ,
    "InternalPromotedResponse": INTERNAL_RESP,
    "LivePlacements": LIVE_PLACEMENTS,
    "PromotionEventsRequest": EVENTS_REQ,
    "PromotionClickRequest": CLICK_REQ,
    "PromotionClickLive": CLICK_LIVE,
    "PromotionClickGone": CLICK_GONE,
    "PlacementStats": STATS,
}


def serve_item(key, pid, surface, position, scope, channel="WEB", slot=None):
    lid = LISTINGS[key][0]
    return {"surface": surface, "position": position, "creativeSlot": slot or f"{surface.lower()}_{position}",
            "placementId": PLACEMENT_IDS[pid],
            "impressionToken": promo_token(PLACEMENT_IDS[pid], surface, lid, scope, position, channel),
            "listing": summary_of(key)}


SERVE_QUERY = {"surfaces": "LOCALITY_TOP,SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "bengaluru",
               "localitySlugs": "bengaluru-koramangala", "bedrooms": 2, "maxPrice": 45000, "sellerType": "OWNER"}


def _token_examples():
    lid = LISTINGS["P2"][0]
    valid = promo_token(PLACEMENT_IDS["P2"], "LOCALITY_TOP", lid, "bengaluru-koramangala", 1)
    body, sig = valid.rsplit(".", 1)
    forged = body + "." + ("A" if sig[0] != "A" else "B") + sig[1:]
    return {
        "secretEnv": "NIVAS_PROMOTION_TOKEN_SECRET",
        "secretSource": "dev default (contains dev-only); override with the env var or scripts/env.sh",
        "iat": FIXED_IAT,
        "webValid": valid,
        "webExpired": promo_token(PLACEMENT_IDS["P2"], "LOCALITY_TOP", lid, "bengaluru-koramangala", 1,
                                  iat=FIXED_IAT - 2 * 24 * 3600),
        "forgedSignature": forged,
        "wrongSecret": promo_token(PLACEMENT_IDS["P2"], "LOCALITY_TOP", lid, "bengaluru-koramangala", 1,
                                   secret="qa1-not-the-secret"),
        "wrongPurpose": tokens.sign("unsub", {"s": "SEARCH", "id": "5a7e0000-0000-4000-8000-000000000001"},
                                    iat=FIXED_IAT),
        "email": promo_token(PLACEMENT_IDS["A1"], "ALERT_EMAIL", LISTINGS["R1"][0], "", 1, "EMAIL"),
        "inApp": promo_token(PLACEMENT_IDS["A1"], "ALERT_EMAIL", LISTINGS["R1"][0], "", 1, "INAPP"),
        "note": "tokens use iat 2026-12-16T15:00:00Z, so WEB ones (24 h) have expired by the time anything runs "
                "and INAPP/EMAIL ones (30 d, DEC-59) expire later; "
                "use `python3 scripts/contract/run.py --mint-promo ...` for fresh ones",
    }


EXAMPLES = {"tokens": _token_examples()}


def _fixtures():
    F = {}
    serve = {
        "context": {"citySlug": "bengaluru", "localitySlug": "bengaluru-koramangala", "listingType": "RENT"},
        "top": [serve_item("P2", "P2", "LOCALITY_TOP", 1, "bengaluru-koramangala"),
                serve_item("P3", "P3", "SEARCH_TOP", 2, "bengaluru")],
        "sidebar": [serve_item("P4", "P4", "SEARCH_SIDEBAR", 1, "bengaluru")],
        "rail": [],
    }
    F["promoted.search"] = fx("PromotedServe", 200, serve, path="/api/v1/search/promoted", query=SERVE_QUERY,
                              headers={"Cache-Control": "public, max-age=60"})
    F["promoted.city"] = fx("PromotedServe", 200, {
        "context": {"citySlug": "bengaluru", "localitySlug": None, "listingType": "RENT"},
        "top": [serve_item("P3", "P3", "SEARCH_TOP", 1, "bengaluru")],
        "sidebar": [serve_item("P4", "P4", "SEARCH_SIDEBAR", 1, "bengaluru")], "rail": []},
        path="/api/v1/search/promoted",
        query={"surfaces": "SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "bengaluru"},
        headers={"Cache-Control": "public, max-age=60"}, notes="city-wide search: no LOCALITY_TOP")
    F["promoted.empty"] = fx("PromotedServe", 200, {"context": {"citySlug": "pune", "localitySlug": None,
                                                                "listingType": "RENT"},
                                                    "top": [], "sidebar": [], "rail": []},
                             path="/api/v1/search/promoted",
                             query={"surfaces": "SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "pune"},
                             headers={"Cache-Control": "public, max-age=60"}, state="PROMOTED_EMPTY")
    F["promoted.fail-open"] = fx("PromotedServe", 200, {"context": {"citySlug": "bengaluru", "localitySlug": None,
                                                                    "listingType": "RENT"},
                                                        "top": [], "sidebar": [], "rail": []},
                                 path="/api/v1/search/promoted",
                                 query={"surfaces": "SEARCH_TOP", "listingType": "RENT", "city": "bengaluru"},
                                 headers={"Cache-Control": "public, max-age=10"}, state="PROMOTED_FAIL_OPEN",
                                 notes="monetization timed out (300 ms): empty arrays, max-age=10")
    F["promoted.similar-rail"] = fx("PromotedServe", 200, {
        "context": {"citySlug": "bengaluru", "localitySlug": None, "listingType": "RENT"},
        "top": [], "sidebar": [],
        "rail": [serve_item("R1", "R1", "SIMILAR_RAIL", 1, "bengaluru"),
                 serve_item("AGENT", "R2", "SIMILAR_RAIL", 2, "bengaluru")]},
        path="/api/v1/search/promoted", query={"surfaces": "SIMILAR_RAIL", "forListing": LISTINGS["RENT2"][0]},
        headers={"Cache-Control": "public, max-age=60"})
    F["promoted.similar-rail.office"] = fx("PromotedServe", 200, {
        "context": {"citySlug": "bengaluru", "localitySlug": None, "listingType": "RENT"},
        "top": [], "sidebar": [], "rail": []},
        path="/api/v1/search/promoted", query={"surfaces": "SIMILAR_RAIL", "forListing": LISTINGS["OFFICE"][0]},
        headers={"Cache-Control": "public, max-age=60"}, notes="empty for OFFICE/SHOP, non-ACTIVE or conquestOptOut")
    for name, q, detail in [
        ("no-surfaces", {"city": "bengaluru"}, "surfaces is required"),
        ("alert-email", {"surfaces": "ALERT_EMAIL", "city": "bengaluru"}, "ALERT_EMAIL is not served here"),
        ("city-home", {"surfaces": "CITY_HOME_HERO", "city": "bengaluru"}, "CITY_HOME_HERO is not served here"),
        ("similar-without-listing", {"surfaces": "SIMILAR_RAIL"}, "SIMILAR_RAIL needs forListing"),
        ("similar-mixed", {"surfaces": "SIMILAR_RAIL,SEARCH_TOP", "forListing": ZERO_ID,
                           "city": "bengaluru"}, "SIMILAR_RAIL cannot be mixed"),
        ("list-without-city", {"surfaces": "SEARCH_TOP", "listingType": "RENT"}, "city is required"),
        ("min-over-max", {"surfaces": "SEARCH_TOP", "city": "bengaluru", "minPrice": 50000, "maxPrice": 1000},
         "minPrice is above maxPrice"),
    ]:
        absent = {"no-surfaces": ["surfaces"], "similar-without-listing": ["forListing"],
                  "list-without-city": ["city"]}.get(name)
        F[f"promoted.invalid.{name}"] = err("invalid_parameter", 400, detail, path="/api/v1/search/promoted", query=q,
                                            absent=absent)
    F["internal.promoted"] = fx("InternalPromotedResponse", 200, {"alert": [{
        "surface": "ALERT_EMAIL", "position": 1, "creativeSlot": "alert_email_1", "placementId": PLACEMENT_IDS["A1"],
        "emailToken": EXAMPLES["tokens"]["email"], "inAppToken": EXAMPLES["tokens"]["inApp"],
        "listing": summary_of("R1")}]},
        method="POST", path="/internal/search/promoted", auth="service",
        req={"surfaces": ["ALERT_EMAIL"], "criteria": {"city": "bengaluru", "listingType": "RENT", "bedrooms": 2},
             "excludeListingIds": [LISTINGS["RENT2"][0]], "excludeOwnerId": "5ee40000-0000-4000-8000-000000000001"})
    F["internal.promoted"]["requestShape"] = "InternalPromotedRequest"
    F["internal.promoted.empty"] = fx("InternalPromotedResponse", 200, {"alert": []}, method="POST",
                                      path="/internal/search/promoted", auth="service",
                                      notes="the alert goes out without a sponsor")
    F["internal.placements.live"] = fx("LivePlacements", 200, {
        "surface": "SEARCH_TOP", "scope": "bengaluru", "listingIds": [LISTINGS["P3"][0]],
        "placements": [{"placementId": PLACEMENT_IDS["P3"], "listingId": LISTINGS["P3"][0], "slotIndex": 1,
                        "endsOn": "2027-01-15"}], "takenOver": False},
        path="/internal/placements/live", query={"surface": "SEARCH_TOP", "scope": "bengaluru"}, auth="service")
    # §3.11
    ev = {"pageViewId": "6f1d2c3b-4a59-4e68-9d7c-8b9a0f1e2d3c",
          "events": [{"token": serve["top"][0]["impressionToken"], "type": "IMPRESSION"},
                     {"token": serve["top"][1]["impressionToken"], "type": "IMPRESSION"},
                     {"token": serve["top"][0]["impressionToken"], "type": "CLICK"}]}
    F["promotion-events.accepted"] = fx("NoBody", 202, None, method="POST", path="/api/v1/analytics/promotion-events",
                                        req=ev)
    F["promotion-events.accepted"]["requestShape"] = "PromotionEventsRequest"
    F["promotion-events.invalid_token"] = err(
        "invalid_token", 400, "A token is not valid", method="POST", path="/api/v1/analytics/promotion-events",
        req={"pageViewId": ev["pageViewId"], "events": [{"token": EXAMPLES["tokens"]["forgedSignature"],
                                                         "type": "IMPRESSION"}]},
        notes="forged, expired or another purpose: nothing in the batch counted")
    F["promotion-events.invalid_parameter"] = err(
        "invalid_parameter", 400, "At most 10 events", method="POST", path="/api/v1/analytics/promotion-events",
        notes="more than 10 events or a malformed pageViewId; the shape is checked before the tokens, so 11 events "
              "with a bad token are invalid_parameter too (DEC-44)")
    F["promotion-clicks.live"] = fx("PromotionClickLive", 200, {"state": "LIVE", "ref": LISTINGS["P2"][1],
                                                                "slug": slug_of("P2"), "citySlug": "bengaluru"},
                                    method="POST", path="/api/v1/analytics/promotion-clicks", auth="edge",
                                    req={"token": EXAMPLES["tokens"]["email"], "userAgent": "Mozilla/5.0",
                                         "secFetchUser": "?1", "method": "GET"})
    F["promotion-clicks.live"]["requestShape"] = "PromotionClickRequest"
    F["promotion-clicks.gone"] = fx("PromotionClickGone", 200, {"state": "GONE", "citySlug": "bengaluru"},
                                    method="POST", path="/api/v1/analytics/promotion-clicks", auth="edge")
    F["promotion-clicks.invalid_token"] = err("invalid_token", 400, "This link is not valid", method="POST",
                                              path="/api/v1/analytics/promotion-clicks", auth="edge",
                                              notes="the web still redirects to /")
    F["internal.analytics.stats"] = fx("PlacementStats", 200, [{"placementId": PLACEMENT_IDS["P2"], "days": [
        {"day": "2026-12-15", "impressions": 120, "clicks": 7, "leads": 1, "eligible": True},
        {"day": "2026-12-16", "impressions": 98, "clicks": 4, "leads": 0, "eligible": True}]}],
        path="/internal/analytics/placements/stats",
        query={"ids": PLACEMENT_IDS["P2"], "from": "2026-12-15", "to": "2026-12-16"}, auth="service")
    return F


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def _serve_check(ctx, a, query, expect_surface_lists=("top", "sidebar")):
    r = ctx.get("/search/promoted", query)
    a.status(r, 200)
    a.shape(r, SERVE)
    a.no_pii(r)
    a.no_exponent(r)
    cc = (r.headers.get("Cache-Control") or "").replace(" ", "")
    a.that(cc.startswith("public,max-age=60") or cc.startswith("public,max-age=10"),
           f"Cache-Control {r.headers.get('Cache-Control')!r}, expected public, max-age=60 (10 when failing open)")
    return r


def c_serve(ctx, a):
    q = {"surfaces": "SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "bengaluru"}
    r = _serve_check(ctx, a, q)
    body = r.json or {}
    for it in body.get("top", []) + body.get("sidebar", []):
        l = it.get("listing") or {}
        a.that(l.get("listingType") == "RENT", f"promoted {l.get('id')} is not RENT (PL-2 context match)")
        a.that(l.get("citySlug") == "bengaluru", f"promoted {l.get('id')} is not in bengaluru (scope)")
        if not tokens.verify("promo", it.get("impressionToken", ""), check_expiry=False):
            a.note("impression token does not verify with the local dev secret (the stack may use another)")


def c_serve_ignores_auth(ctx, a):
    q = {"surfaces": "SEARCH_TOP,SEARCH_SIDEBAR", "listingType": "RENT", "city": "bengaluru"}
    r1 = ctx.get("/search/promoted", q)
    r2 = ctx.get("/search/promoted", q, auth="seeker")
    a.status(r1, 200)
    a.status(r2, 200)

    def ids(r):
        b = r.json or {}
        return sorted((i.get("listing") or {}).get("id") for i in b.get("top", []) + b.get("sidebar", []))

    a.that(ids(r1) == ids(r2), "signed-in and anonymous serve different promoted listings (never personalised)")


def c_similar_rail(ctx, a):
    item = ctx.live_listing(listingType="RENT")
    r = _serve_check(ctx, a, {"surfaces": "SIMILAR_RAIL", "forListing": item["id"]})
    for it in dig(r.json, "rail", default=[]) or []:
        l = it.get("listing") or {}
        a.that(l.get("id") != item["id"], "the rail promotes the viewed listing itself")
        a.that(l.get("listingType") == item.get("listingType"), f"rail {l.get('id')} has another listing type")


def _invalid(query):
    def fn(ctx, a):
        a.problem(ctx.get("/search/promoted", query), 400, "invalid_parameter")
    return fn


def _events(ctx, body):
    return ctx.request("POST", "/analytics/promotion-events", body=body)


def _pv():
    return str(uuid.uuid4())


def _fake_token(n=1, **over):
    claims = {"p": str(uuid.UUID(int=0x7a11 << 112 | n)), "s": "SEARCH_TOP",
              "l": "00000000-0000-4000-8000-000000000000", "k": "bengaluru", "n": 1, "c": "WEB"}
    claims.update(over)
    return tokens.sign("promo", claims)


def c_events_malformed(ctx, a):
    r = _events(ctx, {"pageViewId": "qa1-not-a-uuid", "events": [{"token": _fake_token(), "type": "IMPRESSION"}]})
    a.problem(r, 400, "invalid_parameter")


def c_events_too_many(ctx, a):
    r = _events(ctx, {"pageViewId": _pv(), "events": [{"token": _fake_token(i), "type": "IMPRESSION"}
                                                      for i in range(11)]})
    a.problem(r, 400, "invalid_parameter")


def c_events_too_many_bad_token(ctx, a):
    """be2: the batch shape is checked before any token, so a bad token does not change the answer (DEC-44)."""
    t = _fake_token()
    body, sig = t.rsplit(".", 1)
    forged = f"{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}"
    events = [{"token": forged, "type": "IMPRESSION"}] + [{"token": _fake_token(i), "type": "IMPRESSION"}
                                                          for i in range(1, 11)]
    a.problem(_events(ctx, {"pageViewId": _pv(), "events": events}), 400, "invalid_parameter")


def c_events_forged(ctx, a):
    t = _fake_token()
    body, sig = t.rsplit(".", 1)
    r = _events(ctx, {"pageViewId": _pv(), "events": [{"token": f"{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}",
                                                       "type": "IMPRESSION"}]})
    a.problem(r, 400, "invalid_token")


def c_events_expired(ctx, a):
    t = tokens.sign("promo", {"p": str(uuid.uuid4()), "s": "SEARCH_TOP", "l": "00000000-0000-4000-8000-000000000000",
                              "k": "bengaluru", "n": 1, "c": "WEB"}, ttl_seconds=60, iat=FIXED_IAT - 3 * 86400)
    a.problem(_events(ctx, {"pageViewId": _pv(), "events": [{"token": t, "type": "IMPRESSION"}]}), 400, "invalid_token")


def c_events_wrong_purpose(ctx, a):
    t = tokens.sign("unsub", {"s": "SEARCH", "id": str(uuid.uuid4())})
    a.problem(_events(ctx, {"pageViewId": _pv(), "events": [{"token": t, "type": "IMPRESSION"}]}), 400, "invalid_token")


def c_clicks_need_edge_key(ctx, a):
    r = ctx.request("POST", "/analytics/promotion-clicks",
                    body={"token": _fake_token(), "userAgent": "qa1-contract", "secFetchUser": "?1", "method": "GET"})
    a.that(not (200 <= r.status < 300), f"promotion-clicks without the edge key answered {r.status}")
    a.that(r.status != 404, "promotion-clicks route is missing at the gateway (404)")


def c_clicks_forged(ctx, a):
    if not ctx.edge_key:
        raise NotRun("needs --edge-key (NIVAS_INTERNAL_API_KEY) to call the click endpoint")
    t = _fake_token()
    body, sig = t.rsplit(".", 1)
    r = ctx.request("POST", "/analytics/promotion-clicks", headers={"X-Nivas-Edge-Key": ctx.edge_key},
                    body={"token": f"{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}", "userAgent": "qa1-contract",
                          "secFetchUser": "?1", "method": "GET"})
    a.problem(r, 400, "invalid_token")


def c_internal(ctx, a):
    for p in ("/internal/analytics/placements/stats?ids=x", "/internal/placements/live?surface=SEARCH_TOP&scope=x"):
        r = ctx.get(p)
        a.that(r.status == 404, f"GET {p} at the gateway -> {r.status}, expected 404")
    r = ctx.request("POST", "/internal/search/promoted", body={})
    a.that(r.status == 404, f"POST /internal/search/promoted at the gateway -> {r.status}, expected 404")


CHECKS = [
    LiveCheck("3.10.serve-search", "serve SEARCH_TOP+SIDEBAR: shape, tokens, context match, cache", c_serve),
    LiveCheck("3.10.serve-not-personalised", "Authorization does not change what is served", c_serve_ignores_auth),
    LiveCheck("3.10.serve-similar-rail", "serve SIMILAR_RAIL for a live listing", c_similar_rail),
    LiveCheck("3.10.serve-invalid-no-surfaces", "no surfaces -> 400 invalid_parameter",
              _invalid({"city": "bengaluru"})),
    LiveCheck("3.10.serve-invalid-alert-email", "ALERT_EMAIL is not servable -> 400",
              _invalid({"surfaces": "ALERT_EMAIL", "city": "bengaluru"})),
    LiveCheck("3.10.serve-invalid-city-home", "CITY_HOME_HERO is not servable here -> 400",
              _invalid({"surfaces": "CITY_HOME_HERO", "city": "bengaluru"})),
    LiveCheck("3.10.serve-invalid-similar-no-listing", "SIMILAR_RAIL without forListing -> 400",
              _invalid({"surfaces": "SIMILAR_RAIL"})),
    LiveCheck("3.10.serve-invalid-similar-mixed", "SIMILAR_RAIL mixed with another surface -> 400",
              _invalid({"surfaces": "SIMILAR_RAIL,SEARCH_TOP", "forListing": "00000000-0000-4000-8000-000000000000",
                        "city": "bengaluru"})),
    LiveCheck("3.10.serve-invalid-no-city", "list surface without city -> 400",
              _invalid({"surfaces": "SEARCH_TOP", "listingType": "RENT"})),
    LiveCheck("3.10.serve-invalid-search-params", "search validation applies (minPrice > maxPrice) -> 400",
              _invalid({"surfaces": "SEARCH_TOP", "city": "bengaluru", "minPrice": 50000, "maxPrice": 1000})),
    LiveCheck("3.10.internal-not-at-edge", "internal serve/live/stats paths are 404 at the gateway", c_internal),
    LiveCheck("3.11.events-malformed-page-view", "malformed pageViewId -> 400 invalid_parameter", c_events_malformed),
    LiveCheck("3.11.events-too-many", "11 events -> 400 invalid_parameter", c_events_too_many),
    LiveCheck("3.11.events-too-many-bad-token", "11 events, one with a bad token -> 400 invalid_parameter",
              c_events_too_many_bad_token),
    LiveCheck("3.11.events-forged", "forged signature -> 400 invalid_token", c_events_forged),
    LiveCheck("3.11.events-expired", "expired token -> 400 invalid_token", c_events_expired),
    LiveCheck("3.11.events-wrong-purpose", "token of another purpose -> 400 invalid_token", c_events_wrong_purpose),
    LiveCheck("3.11.clicks-need-edge-key", "click intake is routed and refuses callers without the edge key",
              c_clicks_need_edge_key),
    LiveCheck("3.11.clicks-forged", "click with a forged token -> 400 invalid_token (edge key)", c_clicks_forged),
]
for _c in CHECKS:
    _c.section = _c.id.split(".")[0] + "." + _c.id.split(".")[1]
