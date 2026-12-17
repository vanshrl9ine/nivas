"""§3.12 Discovery: relaxations, stats, nearby localities, price stats, map (search-service, be2)."""

from __future__ import annotations

from ..runner import LiveCheck, dig
from ..schema import Arr, Check, Const, Int, Nullable, Num, Obj, OneOf, Str
from .common import DATE, LISTING_TYPES, MONEY, PROPERTY_TYPES, REF, SLUG, UNKNOWN_SLUG, UUID, err, fx
from .data import LISTINGS

SECTION = "3.12"
TITLE = "Discovery"
FILE = "3.12-discovery.json"

RELAX = Obj(required={
    "total": Int(min=0),
    "removeFilters": Arr(Obj(required={"param": Str(), "label": Str(), "count": Int(min=0)})),
    "widenBudget": Nullable(Obj(required={"maxPrice": MONEY, "count": Int(min=0)})),
    "nearbyLocalities": Arr(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str(), "count": Int(min=0)})),
})


def _stats_rule(v):
    for row in v.get("medianRentByBhk") or []:
        if row.get("count", 0) < 3:
            return "medianRentByBhk rows need at least 3 listings"
    sp = v.get("salePrice")
    if sp is not None and sp.get("count", 0) < 3:
        return "salePrice needs at least 3 listings (else null)"
    return None


STATS = Check(Obj(required={
    "asOf": DATE,
    "live": Obj(required={"rent": Int(min=0), "sale": Int(min=0)}),
    "medianRentByBhk": Arr(Obj(required={"bedrooms": Int(min=0), "median": MONEY, "count": Int(min=3)})),
    "salePrice": Nullable(Obj(required={"min": MONEY, "max": MONEY, "count": Int(min=3)})),
    "typeMix": Arr(Obj(required={"propertyType": Str(enum=PROPERTY_TYPES), "count": Int(min=0)})),
    "ownerListings": Obj(required={"rent": Int(min=0), "sale": Int(min=0)}),
}), _stats_rule, "thresholds")


def _sorted_distance(v):
    d = [x.get("distanceKm", 0) for x in v]
    return None if d == sorted(d) else "nearby localities are not sorted by distance"


NEARBY = Check(Arr(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str(), "distanceKm": Num(min=0),
                                 "liveListings": Int(min=0), "medianRent2Bhk": Nullable(MONEY)})),
               _sorted_distance, "order")
PRICE_STATS = Obj(required={"count": Int(min=0), "median": Nullable(MONEY), "p10": Nullable(MONEY),
                            "p90": Nullable(MONEY)})
MAP_CLUSTERS = Obj(required={"total": Int(min=0), "clusters": Arr(Obj(required={
    "lat": Num(-90, 90), "lon": Num(-180, 180), "count": Int(min=1)}))}, forbid=("pins",))
MAP_PINS = Obj(required={"total": Int(min=0), "pins": Arr(Obj(required={
    "id": UUID, "ref": REF, "slug": SLUG, "lat": Num(-90, 90), "lon": Num(-180, 180), "price": MONEY,
    "bedrooms": Nullable(Int(min=0)), "listingType": Str(enum=LISTING_TYPES)}), max_items=200)}, forbid=("clusters",))
MAP = OneOf(MAP_CLUSTERS, MAP_PINS)

SHAPES = {"Relaxations": RELAX, "AreaStats": STATS, "NearbyLocalities": NEARBY, "InternalPriceStats": PRICE_STATS,
          "MapClusters": MAP_CLUSTERS, "MapPins": MAP_PINS}


def _fixtures():
    F = {}
    F["relaxations"] = fx("Relaxations", 200, {
        "total": 0,
        "removeFilters": [{"param": "bedrooms", "label": "3 BHK", "count": 12}],
        "widenBudget": {"maxPrice": 48000, "count": 5},
        "nearbyLocalities": [{"slug": "bengaluru-hsr-layout", "urlSlug": "hsr-layout", "name": "HSR Layout",
                              "count": 3}]},
        path="/api/v1/search/relaxations",
        query={"city": "bengaluru", "listingType": "RENT", "localitySlugs": "bengaluru-koramangala", "bedrooms": 3,
               "maxPrice": 40000},
        headers={"Cache-Control": "public, max-age=60"})
    F["stats.city"] = fx("AreaStats", 200, {
        "asOf": "2026-12-16", "live": {"rent": 14, "sale": 6},
        "medianRentByBhk": [{"bedrooms": 2, "median": 52000, "count": 9}],
        "salePrice": {"min": 9500000, "max": 31000000, "count": 6},
        "typeMix": [{"propertyType": "APARTMENT", "count": 17}, {"propertyType": "VILLA", "count": 3}],
        "ownerListings": {"rent": 5, "sale": 2}},
        path="/api/v1/search/stats", query={"citySlug": "bengaluru"}, headers={"Cache-Control": "public, max-age=600"})
    F["stats.thin-locality"] = fx("AreaStats", 200, {
        "asOf": "2026-12-16", "live": {"rent": 2, "sale": 0}, "medianRentByBhk": [], "salePrice": None,
        "typeMix": [{"propertyType": "APARTMENT", "count": 1}, {"propertyType": "VILLA", "count": 1}],
        "ownerListings": {"rent": 2, "sale": 0}},
        path="/api/v1/search/stats", query={"citySlug": "bengaluru", "localitySlug": "bengaluru-hebbal"},
        headers={"Cache-Control": "public, max-age=600"}, state="THIN_LOCALITY")
    F["stats.unknown"] = err("place_not_found", 404, "No such place", path="/api/v1/search/stats",
                             query={"citySlug": UNKNOWN_SLUG})
    F["nearby"] = fx("NearbyLocalities", 200, [
        {"slug": "bengaluru-hsr-layout", "urlSlug": "hsr-layout", "name": "HSR Layout", "distanceKm": 2.6,
         "liveListings": 1, "medianRent2Bhk": None},
        {"slug": "bengaluru-indiranagar", "urlSlug": "indiranagar", "name": "Indiranagar", "distanceKm": 4.8,
         "liveListings": 0, "medianRent2Bhk": None},
        {"slug": "bengaluru-hebbal", "urlSlug": "hebbal", "name": "Hebbal", "distanceKm": 11.3,
         "liveListings": 2, "medianRent2Bhk": None}],
        path="/api/v1/search/nearby-localities", query={"localitySlug": "bengaluru-koramangala", "size": 6},
        headers={"Cache-Control": "public, max-age=3600"})
    F["internal.price-stats"] = fx("InternalPriceStats", 200, {"count": 9, "median": 52000, "p10": 41000, "p90": 68000},
                                   path="/internal/search/price-stats", auth="service",
                                   query={"citySlug": "bengaluru", "localitySlug": "bengaluru-koramangala",
                                          "listingType": "RENT", "propertyType": "APARTMENT", "bedrooms": 2})
    F["map.clusters"] = fx("MapClusters", 200, {"total": 134, "clusters": [{"lat": 12.94, "lon": 77.62, "count": 80},
                                                                          {"lat": 13.03, "lon": 77.6, "count": 54}]},
                           path="/api/v1/search/map",
                           query={"city": "bengaluru", "bbox": "77.4,12.8,77.8,13.1", "zoom": 11},
                           headers={"Cache-Control": "public, max-age=60"})
    pins = []
    for key in ["RENT2", "P2", "P3"]:
        lid, ref, t, cslug, lslug, s, lt, pt, bhk, price, *_ = LISTINGS[key]
        from .data import slug_of
        pins.append({"id": lid, "ref": ref, "slug": slug_of(key), "lat": 12.94, "lon": 77.62, "price": price,
                     "bedrooms": bhk, "listingType": lt})
    F["map.pins"] = fx("MapPins", 200, {"total": 3, "pins": pins}, path="/api/v1/search/map",
                       query={"city": "bengaluru", "localitySlugs": "bengaluru-koramangala",
                              "bbox": "77.6,12.92,77.65,12.95", "zoom": 15},
                       headers={"Cache-Control": "public, max-age=60"})
    F["map.needs-bbox"] = err("invalid_parameter", 400, "bbox and zoom are required", path="/api/v1/search/map",
                              query={"city": "bengaluru"}, absent=["bbox"], notes="also without zoom (DEC-90 a)")
    F["map.polygon"] = fx("MapPins", 200, {"total": 3, "pins": pins}, path="/api/v1/search/map",
                          query={"city": "bengaluru", "bbox": "77.4,12.8,77.8,13.1", "zoom": 15,
                                 "polygon": POLYGON},
                          headers={"Cache-Control": "public, max-age=60"},
                          notes="draw-to-search: 3 to 20 lat,lon points, works on /search too (DEC-90 c)")
    F["map.polygon-too-short"] = err("invalid_parameter", 400, "polygon needs 3 to 20 points",
                                     path="/api/v1/search/map",
                                     query={"city": "bengaluru", "bbox": "77.4,12.8,77.8,13.1", "zoom": 15,
                                            "polygon": "12.9,77.6;12.95,77.65"})
    return F


# Koramangala and around, lat,lon pairs (DEC-90 c)
POLYGON = "12.90,77.58;12.97,77.58;12.97,77.66;12.90,77.66"

FIXTURES = _fixtures()


def c_relax(ctx, a):
    q = {"city": "bengaluru", "listingType": "RENT", "localitySlugs": "bengaluru-koramangala", "bedrooms": 3,
         "maxPrice": 40000}
    r = ctx.get("/search/relaxations", q)
    a.status(r, 200)
    a.shape(r, RELAX)
    a.cache(r, "public, max-age=60")
    offered = {f.get("param") for f in dig(r.json, "removeFilters", default=[]) or []}
    present = set(q) - {"city"}
    a.that(offered <= present, f"offers to remove filters that were not in the query: {sorted(offered - present)}")
    # DEC-83 d: every offer finds more than the query itself
    total = dig(r.json, "total", default=0) or 0
    offers = ((dig(r.json, "removeFilters", default=[]) or []) + (dig(r.json, "nearbyLocalities", default=[]) or [])
              + [x for x in [dig(r.json, "widenBudget")] if x])
    a.that(all((o.get("count") or 0) > total for o in offers), f"an offer finds no more than total={total}")


def c_stats(ctx, a):
    r = ctx.get("/search/stats", {"citySlug": "bengaluru"})
    a.status(r, 200)
    a.shape(r, STATS)
    a.cache(r, "public, max-age=600")


def c_stats_unknown(ctx, a):
    a.problem(ctx.get("/search/stats", {"citySlug": UNKNOWN_SLUG}), 404, "place_not_found")


def c_nearby(ctx, a):
    r = ctx.get("/search/nearby-localities", {"localitySlug": "bengaluru-koramangala", "size": 6})
    a.status(r, 200)
    a.shape(r, NEARBY)
    a.cache(r, "public, max-age=3600")
    a.that(all(x.get("slug", "").startswith("bengaluru-") for x in (r.json or [])), "a nearby locality is in another city")
    a.that(len(r.json or []) <= 6, "more than size=6 localities")


def c_map(ctx, a):
    r = ctx.get("/search/map", {"city": "bengaluru", "bbox": "77.4,12.8,77.8,13.1", "zoom": 11})
    a.status(r, 200)
    a.shape(r, MAP)
    a.no_pii(r)
    a.cache(r, "public, max-age=60")


def c_map_needs_bbox(ctx, a):
    a.problem(ctx.get("/search/map", {"city": "bengaluru"}), 400, "invalid_parameter")


def c_map_polygon(ctx, a):
    """DEC-90 c: draw-to-search filters the map (and /search) by a 3 to 20 point polygon; 2 points is 400."""
    q = {"city": "bengaluru", "bbox": "77.4,12.8,77.8,13.1", "zoom": 15}
    r = ctx.get("/search/map", dict(q, polygon=POLYGON))
    a.status(r, 200)
    a.shape(r, MAP)
    a.no_pii(r)
    a.problem(ctx.get("/search/map", dict(q, polygon="12.9,77.6;12.95,77.65")), 400, "invalid_parameter")
    a.status(ctx.get("/search", {"city": "bengaluru", "listingType": "RENT", "polygon": POLYGON}), 200)


def c_internal(ctx, a):
    a.status(ctx.get("/internal/search/price-stats", {"citySlug": "bengaluru"}), 404)


CHECKS = [
    LiveCheck("3.12.relaxations", "relaxations: shape, only present filters offered, cache", c_relax),
    LiveCheck("3.12.stats", "area stats: shape, thresholds, cache", c_stats),
    LiveCheck("3.12.stats-unknown", "stats for an unknown place -> 404 place_not_found", c_stats_unknown),
    LiveCheck("3.12.nearby-localities", "nearby localities: same city, by distance, cache", c_nearby),
    LiveCheck("3.12.map", "map: clusters or pins, public projection, cache", c_map),
    LiveCheck("3.12.map-needs-bbox", "map without bbox and zoom -> 400 invalid_parameter (DEC-90)", c_map_needs_bbox),
    LiveCheck("3.12.map-polygon", "map with a polygon: shape; a 2-point polygon -> 400 (DEC-90)", c_map_polygon),
    LiveCheck("3.12.internal-price-stats-not-at-edge", "/internal/search/price-stats is 404 at the gateway", c_internal),
]
for _c in CHECKS:
    _c.section = SECTION
