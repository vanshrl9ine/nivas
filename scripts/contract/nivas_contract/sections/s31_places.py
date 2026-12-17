"""§3.1 Places (listing-service, be1, BE1-01; F-14 additions BE1-17)."""

from __future__ import annotations

from ..runner import LiveCheck, dig
from ..schema import Arr, Bool, Check, Const, Int, Nullable, Num, Obj, OneOf, Str
from .common import SLUG, UNKNOWN_SLUG, err, fx
from .data import ALIASES, CITIES, EMPTY_CITY, LOCALITIES, city, locality

SECTION = "3.1"
TITLE = "Places"
FILE = "3.1-places.json"

CITY = Obj(required={
    "slug": SLUG, "name": Str(), "state": Str(), "latitude": Num(-90, 90), "longitude": Num(-180, 180),
    "active": Const(True), "pincodePrefixes": Arr(Str(r"^\d{3}$")),
})


def _sorted_unique(v):
    names = [c.get("name") for c in v]
    if names != sorted(names, key=lambda s: (s or "").lower()):
        return "cities are not sorted by name"
    slugs = [c.get("slug") for c in v]
    if len(set(slugs)) != len(slugs):
        return "duplicate city slugs"
    return None


def _loc_slug(v):
    loc, c = v.get("locality"), v.get("city") or {}
    if loc and loc.get("slug") and loc.get("urlSlug") and loc["slug"] != f"{c.get('slug')}-{loc['urlSlug']}":
        return f"locality.slug {loc['slug']!r} is not city slug + '-' + urlSlug"
    return None


CITY_LIST = Check(Arr(CITY, min_items=1), _sorted_unique, "order")
RESOLVE_OK = Check(Obj(required={
    "state": Const("OK"),
    "city": Obj(required={"slug": SLUG, "name": Str(), "state": Str(), "latitude": Num(-90, 90),
                          "longitude": Num(-180, 180)}),
    "locality": Nullable(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str(), "latitude": Num(-90, 90),
                                       "longitude": Num(-180, 180)})),
}), _loc_slug, "locality slug")
RESOLVE_MOVED = Obj(required={
    "state": Const("MOVED"),
    "city": Obj(required={"slug": SLUG}),
    "locality": Nullable(Obj(required={"urlSlug": SLUG})),
})
RESOLVE = OneOf(RESOLVE_OK, RESOLVE_MOVED)
SUGGEST = Arr(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str(), "latitude": Num(-90, 90),
                            "longitude": Num(-180, 180)}))
INTERNAL_PLACES = Obj(required={
    "version": Int(min=0),
    "cities": Arr(Obj(required={"slug": SLUG, "name": Str(), "state": Str(), "active": Bool()}), min_items=1),
    "localities": Arr(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str(), "citySlug": SLUG,
                                    "latitude": Num(-90, 90), "longitude": Num(-180, 180)})),
})

SHAPES = {
    "CityList": CITY_LIST,
    "LocalityCityNames": Arr(Str(), min_items=1),
    "PlaceResolveOk": RESOLVE_OK,
    "PlaceResolveMoved": RESOLVE_MOVED,
    "LocalitySuggest": SUGGEST,
    "InternalPlaces": INTERNAL_PLACES,
}

PLACES_CACHE = {"Cache-Control": "public, max-age=3600", "ETag": 'W/"places-v12"'}


def _city_json(c, full=True):
    slug, name, state, lat, lon, pins = c
    d = {"slug": slug, "name": name, "state": state, "latitude": lat, "longitude": lon}
    if full:
        d.update({"active": True, "pincodePrefixes": pins})
    return d


def _loc_json(l, with_city=False):
    slug, url, name, cslug, lat, lon = l
    d = {"slug": slug, "urlSlug": url, "name": name}
    if with_city:
        d["citySlug"] = cslug
    d.update({"latitude": lat, "longitude": lon})
    return d


def _fixtures():
    F = {}
    F["places.cities"] = fx("CityList", 200, [_city_json(c) for c in CITIES], path="/api/v1/places/cities",
                            headers=PLACES_CACHE, notes=f"{EMPTY_CITY} is an active registry city with 0 listings")
    F["places.cities.not-modified"] = fx("NoBody", 304, None, path="/api/v1/places/cities",
                                         req_headers={"If-None-Match": 'W/"places-v12"'}, headers=PLACES_CACHE)
    F["localities.cities"] = fx("LocalityCityNames", 200, [c[1] for c in CITIES], path="/api/v1/localities/cities",
                                headers=PLACES_CACHE)
    kor = locality("bengaluru-koramangala")
    blr = city("bengaluru")
    F["places.resolve.ok"] = fx("PlaceResolveOk", 200, {"state": "OK", "city": _city_json(blr, False),
                                                         "locality": _loc_json(kor)},
                                path="/api/v1/places/resolve", query={"city": "bengaluru", "locality": "koramangala"},
                                headers=PLACES_CACHE)
    F["places.resolve.case"] = fx("PlaceResolveOk", 200, {"state": "OK", "city": _city_json(blr, False),
                                                           "locality": _loc_json(kor)},
                                  path="/api/v1/places/resolve", query={"city": "BENGALURU", "locality": "Koramangala"},
                                  headers=PLACES_CACHE, notes="input is case-insensitive; output canonical")
    F["places.resolve.city-only"] = fx("PlaceResolveOk", 200, {"state": "OK", "city": _city_json(blr, False),
                                                                "locality": None},
                                       path="/api/v1/places/resolve", query={"city": "bengaluru"}, absent=["locality"],
                                       headers=PLACES_CACHE)
    F["places.resolve.empty-city"] = fx("PlaceResolveOk", 200,
                                        {"state": "OK", "city": _city_json(city(EMPTY_CITY), False), "locality": None},
                                        path="/api/v1/places/resolve", query={"city": EMPTY_CITY},
                                        headers=PLACES_CACHE, state="REGISTRY_CITY_NO_LISTINGS")
    for alias, canon in ALIASES.items():
        F[f"places.resolve.moved.{alias}"] = fx(
            "PlaceResolveMoved", 200, {"state": "MOVED", "city": {"slug": canon}, "locality": None},
            path="/api/v1/places/resolve", query={"city": alias}, headers=PLACES_CACHE, state="MOVED_CITY")
    F["places.resolve.moved.with-locality"] = fx(
        "PlaceResolveMoved", 200, {"state": "MOVED", "city": {"slug": "bengaluru"}, "locality": {"urlSlug": "koramangala"}},
        path="/api/v1/places/resolve", query={"city": "Bangalore", "locality": "Koramangala"}, headers=PLACES_CACHE,
        state="MOVED_CITY", notes="input is case-insensitive; output canonical")
    F["places.resolve.unknown-city"] = err("place_not_found", 404, f"No city called {UNKNOWN_SLUG}",
                                           path="/api/v1/places/resolve", query={"city": UNKNOWN_SLUG},
                                           state="UNKNOWN_CITY")
    F["places.resolve.unknown-locality"] = err("place_not_found", 404, f"No locality called {UNKNOWN_SLUG} in Bengaluru",
                                               path="/api/v1/places/resolve",
                                               query={"city": "bengaluru", "locality": UNKNOWN_SLUG})
    F["places.resolve.missing-city"] = err("invalid_parameter", 400, "city is required",
                                           path="/api/v1/places/resolve", absent=["city"])
    F["localities.suggest"] = fx("LocalitySuggest", 200,
                                 [_loc_json(kor)], path="/api/v1/localities/suggest",
                                 query={"city": "bengaluru", "q": "kor"})
    F["internal.places"] = fx("InternalPlaces", 200, {
        "version": 12,
        "cities": [{"slug": c[0], "name": c[1], "state": c[2], "active": True} for c in CITIES],
        "localities": [_loc_json(l, True) for l in LOCALITIES],
    }, path="/internal/places", auth="service")
    # listing create/update city and pincode errors live in 3.2-listings.json (listing.create.*)
    return F


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def c_cities(ctx, a):
    r = ctx.get("/places/cities")
    a.status(r, 200)
    a.shape(r, CITY_LIST)
    a.cache(r, "public, max-age=3600")
    a.header(r, "ETag", r'^W/"places-v\d+"$')
    a.conditional_304(ctx, r, "/places/cities")


def c_locality_cities(ctx, a):
    r = ctx.get("/localities/cities")
    a.status(r, 200)
    a.shape(r, SHAPES["LocalityCityNames"])
    a.cache(r, "public, max-age=3600")
    a.header(r, "ETag", r'^W/"places-v\d+"$')


def c_resolve_ok(ctx, a):
    r = ctx.get("/places/resolve", {"city": "bengaluru", "locality": "koramangala"})
    a.status(r, 200)
    a.shape(r, RESOLVE_OK)
    body = r.json or {}
    a.that(dig(body, "city", "slug") == "bengaluru", "city.slug is not bengaluru")
    a.that(dig(body, "locality", "urlSlug") == "koramangala", "locality.urlSlug is not koramangala")
    a.cache(r, "public, max-age=3600")


def c_resolve_city_only(ctx, a):
    r = ctx.get("/places/resolve", {"city": "bengaluru"})
    a.status(r, 200)
    a.shape(r, RESOLVE_OK)
    a.that(isinstance(r.json, dict) and r.json.get("locality", "x") is None, "locality must be null when not requested")


def c_resolve_alias(ctx, a):
    r = ctx.get("/places/resolve", {"city": "bangalore"})
    a.status(r, 200)
    a.shape(r, RESOLVE_MOVED)
    a.that(dig(r.json, "city", "slug") == "bengaluru", "alias bangalore must point at bengaluru")


def c_resolve_case(ctx, a):
    r = ctx.get("/places/resolve", {"city": "BENGALURU", "locality": "Koramangala"})
    a.status(r, 200)
    a.shape(r, RESOLVE)
    b = r.json or {}
    a.that((b.get("city") or {}).get("slug") == "bengaluru", "output must be canonical (bengaluru)")


def c_resolve_unknown(ctx, a):
    a.problem(ctx.get("/places/resolve", {"city": UNKNOWN_SLUG}), 404, "place_not_found")


def c_resolve_unknown_locality(ctx, a):
    a.problem(ctx.get("/places/resolve", {"city": "bengaluru", "locality": UNKNOWN_SLUG}), 404, "place_not_found")


def c_resolve_missing(ctx, a):
    a.problem(ctx.get("/places/resolve"), 400, "invalid_parameter")


def c_suggest(ctx, a):
    r = ctx.get("/localities/suggest", {"city": "bengaluru", "q": "kor"})
    a.status(r, 200)
    a.shape(r, SUGGEST)
    items = r.json if isinstance(r.json, list) else []
    a.that(bool(items), "no suggestion for 'kor' in bengaluru")


def c_internal_edge(ctx, a):
    r = ctx.get("/internal/places")
    a.status(r, 404)


CHECKS = [
    LiveCheck("3.1.places-cities", "GET /places/cities: shape, order, cache headers, ETag, 304", c_cities),
    LiveCheck("3.1.localities-cities-cache", "GET /localities/cities gains the places cache headers", c_locality_cities),
    LiveCheck("3.1.resolve-ok", "resolve city+locality -> OK, canonical slugs", c_resolve_ok),
    LiveCheck("3.1.resolve-city-only", "resolve city only -> locality null", c_resolve_city_only),
    LiveCheck("3.1.resolve-alias", "resolve alias bangalore -> MOVED bengaluru", c_resolve_alias),
    LiveCheck("3.1.resolve-case", "resolve is case-insensitive, output canonical", c_resolve_case),
    LiveCheck("3.1.resolve-unknown-city", "unknown city -> 404 place_not_found", c_resolve_unknown),
    LiveCheck("3.1.resolve-unknown-locality", "unknown locality -> 404 place_not_found", c_resolve_unknown_locality),
    LiveCheck("3.1.resolve-missing-city", "no city -> 400 invalid_parameter", c_resolve_missing),
    LiveCheck("3.1.localities-suggest", "GET /localities/suggest items {slug,urlSlug,name,lat,lon}", c_suggest),
    LiveCheck("3.1.internal-places-not-at-edge", "/internal/places is 404 at the gateway", c_internal_edge),
]
for _c in CHECKS:
    _c.section = SECTION
