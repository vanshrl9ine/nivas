"""§3.4 Search, home, similar and sitemap buckets (search-service, be2)."""

from __future__ import annotations

from ..runner import LiveCheck, dig, NotRun
from ..schema import Arr, Bool, Check, Const, Int, Nullable, Num, Obj, Str
from .common import (promo_token, LISTING_TYPES, MONEY, PROPERTY_SUMMARY, PROPERTY_TYPES, SELLER_TYPES, SLUG, DATETIME, err, fx,
                     NO_STORE, UNKNOWN_SLUG, ZERO_ID)
from .data import EMPTY_CITY, LISTINGS, TAKEOVER_CITY, summary_of

SECTION = "3.4"
TITLE = "Search, home, similar, sitemap buckets"
FILE = "3.4-search.json"

FACET = Obj(required={"key": Str(), "label": Str(), "count": Int(min=0)})
LOCALITY_FACET = Obj(required={"key": SLUG, "urlSlug": SLUG, "label": Str(), "count": Int(min=0)})
SEARCH = Obj(required={
    "results": Obj(required={"content": Arr(PROPERTY_SUMMARY), "page": Int(min=0), "size": Int(min=0),
                             "totalElements": Int(min=0), "totalPages": Int(min=0), "hasNext": Bool()}),
    "facets": Obj(required={"localities": Arr(LOCALITY_FACET)}, optional={
        "bedrooms": Arr(FACET), "furnishing": Arr(FACET), "amenities": Arr(FACET), "propertyType": Arr(FACET)}),
    "priceStats": Obj(required={"median": Nullable(MONEY)}),
})


SECTION_SHAPE = Obj(required={"id": Str(), "title": Str(), "kind": Str(enum=("ORGANIC", "PROMOTED")),
                              "listings": Arr(PROPERTY_SUMMARY)})


def _promoted_items(v):
    for s in v.get("sections", []):
        if s.get("kind") == "PROMOTED":
            for i, l in enumerate(s.get("listings", [])):
                if "promotion" not in l:
                    return f"sections[{s.get('id')}].listings[{i}] is PROMOTED but has no promotion block"
    return None


HOME_CITY = Check(Obj(required={
    "city": Obj(required={"slug": SLUG, "name": Str()}),
    "takeover": Bool(),
    "sections": Arr(SECTION_SHAPE),
}), _promoted_items, "promotion")
HOME = Check(Obj(required={"sections": Arr(SECTION_SHAPE)}), _promoted_items, "promotion")
SUMMARY_LIST = Arr(PROPERTY_SUMMARY)
BUCKETS = Obj(required={
    "buckets": Arr(Obj(required={
        "listingType": Str(enum=LISTING_TYPES), "propertyType": Str(enum=PROPERTY_TYPES),
        "bedrooms": Nullable(Int(min=0)), "sellerType": Str(enum=SELLER_TYPES), "citySlug": SLUG,
        "localitySlug": Nullable(SLUG), "localityUrlSlug": Nullable(SLUG), "count": Int(min=1),
        "minPrice": MONEY, "lastModified": DATETIME}), max_items=1000),
    "after": Nullable(Str()),
})

SHAPES = {
    "SearchResponse": SEARCH,
    "HomeCity": HOME_CITY,
    "Home": HOME,
    "PropertySummaryList": SUMMARY_LIST,
    "SitemapBuckets": BUCKETS,
    "PropertySummary": PROPERTY_SUMMARY,
}


def _search_body(keys, total=None, localities=None):
    content = [summary_of(k) for k in keys]
    total = len(content) if total is None else total
    return {
        "results": {"content": content, "page": 0, "size": 20, "totalElements": total,
                    "totalPages": max(1, -(-total // 20)), "hasNext": total > 20},
        "facets": {
            "localities": localities if localities is not None else [
                {"key": "bengaluru-koramangala", "urlSlug": "koramangala", "label": "Koramangala", "count": 6},
                {"key": "bengaluru-hsr-layout", "urlSlug": "hsr-layout", "label": "HSR Layout", "count": 1},
                {"key": "bengaluru-hebbal", "urlSlug": "hebbal", "label": "Hebbal", "count": 2}],
            "bedrooms": [{"key": "2", "label": "2", "count": 7}],
        },
        "priceStats": {"median": 52000},
        "tookMillis": 12,
    }


BLR_RENT = ["RENT2", "AGENT", "SCRIPT", "P2", "P3", "P4", "HEBBAL2", "R1"]
ALL_ACTIVE = ["LIVE", "RENT2", "AGENT", "SCRIPT", "OFFICE", "TAKEOVER", "P2", "P3", "P4", "HEBBAL2", "R1"]
SEARCH_CACHE = {"Cache-Control": "public, max-age=30"}


def _fixtures():
    F = {}
    F["search.all"] = fx("SearchResponse", 200, _search_body(ALL_ACTIVE), path="/api/v1/search", headers=SEARCH_CACHE,
                         notes="no filters: every ACTIVE listing, newest first; also the mock's answer to searches "
                               "no other fixture matches")
    F["search.rent"] = fx("SearchResponse", 200, _search_body([k for k in ALL_ACTIVE if LISTINGS[k][6] == "RENT"]),
                          path="/api/v1/search", query={"listingType": "RENT"}, headers=SEARCH_CACHE)
    F["search.bengaluru"] = fx("SearchResponse", 200,
                               _search_body([k for k in ALL_ACTIVE if LISTINGS[k][3] == "bengaluru"]),
                               path="/api/v1/search", query={"city": "bengaluru"}, headers=SEARCH_CACHE)
    F["search.bengaluru.rent.by-name"] = fx("SearchResponse", 200, _search_body(BLR_RENT), path="/api/v1/search",
                                            query={"city": "Bengaluru", "listingType": "RENT"}, headers=SEARCH_CACHE,
                                            notes="city accepts the slug or the name (same results)")
    F["search.bengaluru.rent"] = fx("SearchResponse", 200, _search_body(BLR_RENT), path="/api/v1/search",
                                    query={"city": "bengaluru", "listingType": "RENT"},
                                    headers={"Cache-Control": "public, max-age=30"})
    F["search.bengaluru.rent.signed-in"] = fx("SearchResponse", 200, _search_body(BLR_RENT), path="/api/v1/search",
                                              query={"city": "bengaluru", "listingType": "RENT"}, auth="U",
                                              headers=NO_STORE)
    F["search.koramangala.2bhk"] = fx("SearchResponse", 200, _search_body(["RENT2", "P2", "P3", "P4", "R1"]),
                                      path="/api/v1/search",
                                      query={"city": "bengaluru", "listingType": "RENT",
                                             "localitySlugs": "bengaluru-koramangala", "bedrooms": 2},
                                      headers={"Cache-Control": "public, max-age=30"})
    F["search.thin-locality"] = fx("SearchResponse", 200,
                                   _search_body(["SCRIPT", "HEBBAL2"], localities=[
                                       {"key": "bengaluru-hebbal", "urlSlug": "hebbal", "label": "Hebbal", "count": 2}]),
                                   path="/api/v1/search", query={"city": "bengaluru", "localitySlugs": "bengaluru-hebbal"},
                                   headers={"Cache-Control": "public, max-age=30"}, state="THIN_LOCALITY")
    F["search.by-owner"] = fx("SearchResponse", 200, _search_body(["RENT2", "P2", "P3", "P4", "R1", "HEBBAL2"]),
                              path="/api/v1/search", query={"city": "bengaluru", "listingType": "RENT",
                                                            "sellerType": "OWNER"},
                              headers={"Cache-Control": "public, max-age=30"})
    F["search.empty-city"] = fx("SearchResponse", 200, _search_body([], localities=[]), path="/api/v1/search",
                                query={"city": EMPTY_CITY, "size": 0}, headers={"Cache-Control": "public, max-age=30"},
                                state="REGISTRY_CITY_NO_LISTINGS")
    F["search.result-window"] = err("result_window_exceeded", 400, "Results past 10,000 are not available",
                                    path="/api/v1/search", query={"page": 10000, "size": 1})
    F["search.min-over-max"] = err("invalid_parameter", 400, "minPrice is above maxPrice", path="/api/v1/search",
                                   query={"minPrice": 50000, "maxPrice": 10000})
    F["search.negative-bedrooms"] = err("invalid_parameter", 400, "bedrooms must be 0 or more",
                                        path="/api/v1/search", query={"bedrooms": -1})
    home_cache = {"Cache-Control": "public, max-age=60, s-maxage=300"}
    F["home.city"] = fx("HomeCity", 200, {
        "city": {"slug": "bengaluru", "name": "Bengaluru"}, "takeover": False,
        "sections": [{"id": "recent", "title": "Recently listed in Bengaluru", "kind": "ORGANIC",
                      "listings": [summary_of(k) for k in ["RENT2", "LIVE", "AGENT", "P2", "P3", "R1"]]}]},
        path="/api/v1/home/bengaluru", headers=home_cache,
        notes="trending omitted below NIVAS_TRENDING_MIN_LISTINGS (T-18); recent takes its place")
    F["home.city.alias"] = fx("HomeCity", 200, {
        "city": {"slug": "bengaluru", "name": "Bengaluru"}, "takeover": False,
        "sections": [{"id": "recent", "title": "Recently listed in Bengaluru", "kind": "ORGANIC",
                      "listings": [summary_of("RENT2")]}]}, path="/api/v1/home/BANGALORE", headers=home_cache,
        notes="aliases and any letter case answer with the canonical city")
    takeover_item = summary_of("TAKEOVER", promotion={
        "surface": "CITY_HOME_HERO", "position": 1, "creativeSlot": "city_home_hero_1",
        "placementId": "7a110000-0000-4000-8000-000000000008",
        "impressionToken": promo_token("7a110000-0000-4000-8000-000000000008", "CITY_HOME_HERO",
                                       LISTINGS["TAKEOVER"][0], TAKEOVER_CITY, 1)})
    F["home.city.takeover"] = fx("HomeCity", 200, {
        "city": {"slug": TAKEOVER_CITY, "name": "Mumbai"}, "takeover": True,
        "sections": [{"id": "takeover", "title": "Featured in Mumbai", "kind": "PROMOTED", "listings": [takeover_item]},
                     {"id": "also-here", "title": "Also available in Mumbai", "kind": "ORGANIC", "listings": []}]},
        path=f"/api/v1/home/{TAKEOVER_CITY}", headers=home_cache, state="TAKEOVER_CITY",
        notes="impressionToken signed with the dev promotion secret")
    F["home.city.empty"] = fx("HomeCity", 200, {"city": {"slug": EMPTY_CITY, "name": "Jaipur"}, "takeover": False,
                                                "sections": [{"id": "recent", "title": "Recently listed in Jaipur",
                                                              "kind": "ORGANIC", "listings": []}]},
                              path=f"/api/v1/home/{EMPTY_CITY}", headers=home_cache, state="REGISTRY_CITY_NO_LISTINGS")
    F["home.city.unknown"] = err("city_not_found", 404, f"No city called {UNKNOWN_SLUG}",
                                 path=f"/api/v1/home/{UNKNOWN_SLUG}", state="UNKNOWN_CITY")
    F["home.national"] = fx("Home", 200, {"city": None, "takeover": False, "sections": [
        {"id": "recent", "title": "Recently listed", "kind": "ORGANIC",
         "listings": [summary_of(k) for k in ["RENT2", "TAKEOVER", "LIVE"]]}]},
        path="/api/v1/home", headers=home_cache)
    F["search.trending"] = fx("PropertySummaryList", 200, [summary_of("RENT2"), summary_of("P2")],
                              path="/api/v1/search/trending", query={"city": "bengaluru"}, headers=home_cache)
    sim = [summary_of(k) for k in ["P2", "P3", "P4", "R1", "AGENT", "HEBBAL2"]]
    F["similar"] = fx("PropertySummaryList", 200, sim, path=f"/api/v1/properties/{LISTINGS['RENT2'][0]}/similar",
                      query={"size": 8}, headers={"Cache-Control": "public, max-age=300"})
    F["similar.unknown"] = fx("PropertySummaryList", 200, [], path=f"/api/v1/properties/{ZERO_ID}/similar",
                              query={"size": 8}, headers={"Cache-Control": "public, max-age=300"},
                              notes="unknown id -> []")
    F["similar.not-active"] = fx("PropertySummaryList", 200, [],
                                 path=f"/api/v1/properties/{LISTINGS['GONE'][0]}/similar",
                                 query={"size": 8}, headers={"Cache-Control": "public, max-age=300"},
                                 notes="non-ACTIVE id -> []")
    # DEC-60: above 12 is capped (200, at most 12 items); below 1 or not a number is 400.
    F["similar.size-too-big"] = fx("PropertySummaryList", 200, sim,
                                   path=f"/api/v1/properties/{LISTINGS['RENT2'][0]}/similar", query={"size": 50},
                                   headers={"Cache-Control": "public, max-age=300"},
                                   notes="DEC-60: size above 12 is capped at 12, not refused")
    F["similar.size-zero"] = err("invalid_parameter", 400, "size must be at least 1",
                                 path=f"/api/v1/properties/{LISTINGS['RENT2'][0]}/similar", query={"size": 0})
    F["sitemap.buckets"] = fx("SitemapBuckets", 200, {"buckets": [
        {"listingType": "RENT", "propertyType": "APARTMENT", "bedrooms": 2, "sellerType": "OWNER",
         "citySlug": "bengaluru", "localitySlug": "bengaluru-koramangala", "localityUrlSlug": "koramangala",
         "count": 5, "minPrice": 40000, "lastModified": "2026-12-16T14:06:43Z"},
        {"listingType": "RENT", "propertyType": "APARTMENT", "bedrooms": 2, "sellerType": "OWNER",
         "citySlug": "bengaluru", "localitySlug": None, "localityUrlSlug": None,
         "count": 6, "minPrice": 40000, "lastModified": "2026-12-16T14:06:43Z"},
        {"listingType": "RENT", "propertyType": "OFFICE", "bedrooms": None, "sellerType": "AGENT",
         "citySlug": "bengaluru", "localitySlug": "bengaluru-koramangala", "localityUrlSlug": "koramangala",
         "count": 1, "minPrice": 180000, "lastModified": "2026-12-16T14:06:43Z"}],
        "after": None}, path="/api/v1/seo/sitemap/buckets", headers={"Cache-Control": "public, max-age=900"})
    return F


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def c_search(ctx, a):
    r = ctx.get("/search", {"city": "bengaluru", "size": 5})
    a.status(r, 200)
    a.shape(r, SEARCH)
    a.no_pii(r)
    a.no_exponent(r)
    a.cache(r, "public, max-age=30")
    for i in dig(r.json, "results", "content", default=[]) or []:
        a.that(i.get("city") == "Bengaluru", f"city {i.get('city')!r} is not the canonical name Bengaluru")
        a.that(i.get("citySlug") == "bengaluru", f"citySlug {i.get('citySlug')!r} for city=bengaluru")


def c_search_slug_or_name(ctx, a):
    t1 = ctx.get("/search", {"city": "bengaluru", "listingType": "RENT", "size": 1})
    t2 = ctx.get("/search", {"city": "Bengaluru", "listingType": "RENT", "size": 1})
    a.status(t1, 200)
    a.status(t2, 200)
    n1 = ((t1.json or {}).get("results") or {}).get("totalElements")
    n2 = ((t2.json or {}).get("results") or {}).get("totalElements")
    a.that(n1 == n2, f"city=bengaluru gives {n1} results, city=Bengaluru gives {n2}")


def c_search_private(ctx, a):
    r = ctx.get("/search", {"city": "bengaluru", "listingType": "RENT", "size": 1}, auth="seeker")
    a.status(r, 200)
    a.cache(r, "private, no-store")


def c_search_seller_type(ctx, a):
    r = ctx.get("/search", {"city": "bengaluru", "listingType": "RENT", "sellerType": "OWNER", "size": 20})
    a.status(r, 200)
    for i in dig(r.json, "results", "content", default=[]) or []:
        a.that(i.get("sellerType") == "OWNER", f"{i.get('id')} sellerType {i.get('sellerType')!r} with sellerType=OWNER")


def c_search_window(ctx, a):
    a.problem(ctx.get("/search", {"page": 10000, "size": 1}), 400, "result_window_exceeded")


def c_search_min_max(ctx, a):
    a.problem(ctx.get("/search", {"minPrice": 50000, "maxPrice": 10000}), 400, "invalid_parameter")


def c_search_neg_bed(ctx, a):
    a.problem(ctx.get("/search", {"bedrooms": -1}), 400, "invalid_parameter")


def _one_of_trending_or_recent(a, r):
    """DEC-86 (BE2-25): a home page shows exactly one of the sections trending and recent."""
    ids = [x.get("id") for x in dig(r.json, "sections", default=[]) or [] if isinstance(x, dict)]
    a.that(("trending" in ids) != ("recent" in ids), f"expected exactly one of trending and recent in {ids}")


def c_home_city(ctx, a):
    r = ctx.get("/home/bengaluru")
    a.status(r, 200)
    a.shape(r, HOME_CITY)
    a.no_pii(r)
    a.no_exponent(r)
    a.cache(r, "public, max-age=60, s-maxage=300")
    a.that(dig(r.json, "city", "slug") == "bengaluru", "city.slug must be bengaluru")
    _one_of_trending_or_recent(a, r)


def c_home_alias(ctx, a):
    r = ctx.get("/home/BANGALORE")
    a.status(r, 200)
    a.that(dig(r.json, "city", "slug") == "bengaluru",
           f"alias BANGALORE must answer city.slug bengaluru, got {dig(r.json, 'city')!r}")


def c_home_unknown(ctx, a):
    a.problem(ctx.get(f"/home/{UNKNOWN_SLUG}"), 404, "city_not_found")


def c_home_national(ctx, a):
    r = ctx.get("/home")
    a.status(r, 200)
    a.shape(r, HOME)
    a.cache(r, "public, max-age=60, s-maxage=300")
    _one_of_trending_or_recent(a, r)


def c_trending(ctx, a):
    r = ctx.get("/search/trending", {"city": "bengaluru"})
    a.status(r, 200)
    a.cache(r, "public, max-age=60, s-maxage=300")


def c_similar(ctx, a):
    item = ctx.live_listing(listingType="RENT")
    r = ctx.get(f"/properties/{item['id']}/similar", {"size": 8})
    a.status(r, 200)
    a.shape(r, SUMMARY_LIST)
    a.no_pii(r)
    a.cache(r, "public, max-age=300")
    for s in r.json or []:
        a.that(s.get("id") != item["id"], "similar contains the listing itself")
        a.that(s.get("listingType") == item.get("listingType"), f"{s.get('id')} listingType differs")
        if "citySlug" in item:
            a.that(s.get("citySlug") == item.get("citySlug"), f"{s.get('id')} is in another city")
        else:
            a.that((s.get("city") or "").lower() == (item.get("city") or "").lower(), f"{s.get('id')} is in another city")


def c_similar_unknown(ctx, a):
    r = ctx.get(f"/properties/{ZERO_ID}/similar", {"size": 8})
    a.status(r, 200)
    a.that(r.json == [], f"unknown id must give [] (got {str(r.json)[:80]})")


def c_similar_size(ctx, a):
    """DEC-60: size above 12 is capped at 12 (200); size 0 is 400 invalid_parameter."""
    item = ctx.live_listing(listingType="RENT")
    r = ctx.get(f"/properties/{item['id']}/similar", {"size": 50})
    a.status(r, 200)
    a.that(isinstance(r.json, list) and len(r.json) <= 12, f"size=50 returned {len(r.json or [])} items, cap is 12")
    a.problem(ctx.get(f"/properties/{item['id']}/similar", {"size": 0}), 400, "invalid_parameter")


def c_buckets(ctx, a):
    r = ctx.get("/seo/sitemap/buckets")
    a.status(r, 200)
    a.shape(r, BUCKETS)
    a.cache(r, "public, max-age=900")


CHECKS = [
    LiveCheck("3.4.search-shape", "GET /search: PropertySummary fields, locality facet, cache, no PII", c_search),
    LiveCheck("3.4.search-city-slug-or-name", "city accepts slug or name (same totals)", c_search_slug_or_name),
    LiveCheck("3.4.search-signed-in-private", "authenticated search -> private, no-store", c_search_private),
    LiveCheck("3.4.search-seller-type", "sellerType=OWNER returns only OWNER cards", c_search_seller_type),
    LiveCheck("3.4.search-result-window", "past 10,000 -> 400 result_window_exceeded", c_search_window),
    LiveCheck("3.4.search-min-over-max", "minPrice > maxPrice -> 400 invalid_parameter", c_search_min_max),
    LiveCheck("3.4.search-negative-bedrooms", "bedrooms=-1 -> 400 invalid_parameter", c_search_neg_bed),
    LiveCheck("3.4.home-city", "GET /home/bengaluru: city{slug,name}, sections, cache", c_home_city),
    LiveCheck("3.4.home-city-alias", "GET /home/BANGALORE -> city.slug bengaluru", c_home_alias),
    LiveCheck("3.4.home-city-unknown", "unknown city -> 404 city_not_found", c_home_unknown),
    LiveCheck("3.4.home-national", "GET /home: sections, cache", c_home_national),
    LiveCheck("3.4.trending-cache", "GET /search/trending cache headers", c_trending),
    LiveCheck("3.4.similar", "similar: same city and type, not itself, cache", c_similar),
    LiveCheck("3.4.similar-unknown", "similar for unknown id -> []", c_similar_unknown),
    LiveCheck("3.4.similar-size-cap", "similar size=50 -> 200 capped at 12; size=0 -> 400 (DEC-60)",
              c_similar_size),
    LiveCheck("3.4.sitemap-buckets", "GET /seo/sitemap/buckets shape and cache", c_buckets),
]
for _c in CHECKS:
    _c.section = SECTION
