"""§3.2 Listing identity, slug and SEO detail; §3.3 sitemap listing feed (listing-service, be1)."""

from __future__ import annotations

from ..runner import LiveCheck, dig, NotRun
from ..schema import Arr, Bool, Check, Const, Int, MapOf, Nullable, Num, Obj, OneOf, Str
from ..slugs import listing_slug
from .common import (ADDRESS_VISIBILITY, CONTACT_PREFERENCE, DATE, DATETIME, FACING, FIELD_ERROR, FURNISHING,
                     GONE_STATUSES, LISTING_TYPES, MONEY, NO_STORE, POSSESSION, PROPERTY_TYPES, PUBLIC_FORBID, REF,
                     SELLER_TYPES, SLUG, STATUSES, TENANT_PREF, URL, UUID, err, field_problem, fx, problem,
                     problem_body)
from .data import LISTINGS, city, locality, slug_of

SECTION = "3.2"
TITLE = "Listing identity, SEO detail and sitemap feed"
FILE = "3.2-listings.json"

SELLER = Check(Obj(required={
    "displayName": Str(r"^(Owner|Agent|\S+( \S\.)?)$"), "type": Str(enum=SELLER_TYPES), "phoneVerified": Bool(),
    "agencyName": Nullable(Str()), "reraNumber": Nullable(Str()), "reraState": Nullable(Str()),
}, forbid=("phone", "email", "id", "fullName")),
    lambda v: None if v.get("type") == "AGENT" or (v.get("agencyName") is None and v.get("reraNumber") is None
                                                    and v.get("reraState") is None)
    else "agency/RERA fields are only for AGENT sellers (F-30)", "seller fields")

IMAGE = Obj(required={"url": URL, "caption": Nullable(Str()), "width": Nullable(Int(min=1)),
                      "height": Nullable(Int(min=1)), "position": Int(min=0)},
            optional={"og": URL})


def _decimals_ok(v, places):
    return v is None or round(v, places) == v


def _address_rule(v):
    vis = v.get("addressVisibility")
    if vis is None:
        return None
    if vis == "PRIVATE":
        if v.get("addressLine") is not None:
            return "PRIVATE address must have addressLine null (F-27)"
        if not (_decimals_ok(v.get("latitude"), 2) and _decimals_ok(v.get("longitude"), 2)):
            return "PRIVATE address: latitude/longitude must be rounded to 2 dp"
    if vis == "PUBLIC" and not (_decimals_ok(v.get("latitude"), 3) and _decimals_ok(v.get("longitude"), 3)):
        return "PUBLIC address: latitude/longitude must be rounded to 3 dp"
    return None


def _detail_slug_rule(v):
    c = v.get("city") or {}
    loc = v.get("locality") or {}
    try:
        want = listing_slug(v["propertyType"], v["listingType"], v.get("bedrooms"), loc.get("urlSlug"), c["slug"])
    except KeyError as e:
        return f"cannot compute slug: missing {e}"
    return None if v.get("slug") == want else f"slug {v.get('slug')!r} != computed {want!r}"


_SEO_DETAIL = Obj(required={
    "id": UUID, "ref": REF, "slug": SLUG, "status": Const("ACTIVE"),
    "listingType": Str(enum=LISTING_TYPES), "propertyType": Str(enum=PROPERTY_TYPES),
    "title": Str(), "description": Nullable(Str()),
    "price": MONEY, "pricePerSqft": Nullable(Num(min=0)), "maintenanceMonthly": Nullable(MONEY),
    "securityDeposit": Nullable(MONEY), "priceNegotiable": Bool(), "availableFrom": Nullable(DATE),
    "bedrooms": Nullable(Int(min=0)), "bathrooms": Nullable(Int(min=0)), "balconies": Nullable(Int(min=0)),
    "furnishing": Nullable(Str(enum=FURNISHING)), "carpetAreaSqft": Nullable(Int(min=0)),
    "builtUpAreaSqft": Nullable(Int(min=0)), "floorNumber": Nullable(Int()), "totalFloors": Nullable(Int(min=0)),
    "ageYears": Nullable(Int(min=0)), "facing": Nullable(Str(enum=FACING)),
    "possessionStatus": Nullable(Str(enum=POSSESSION)), "tenantPreference": Nullable(Str(enum=TENANT_PREF)),
    "reraId": Nullable(Str()),
    "city": Obj(required={"slug": SLUG, "name": Str(), "state": Str()}),
    "locality": Nullable(Obj(required={"slug": SLUG, "urlSlug": SLUG, "name": Str()})),
    "addressVisibility": Str(enum=ADDRESS_VISIBILITY), "addressLine": Nullable(Str()),
    "pincode": Nullable(Str(r"^\d{6}$")), "latitude": Nullable(Num(-90, 90)), "longitude": Nullable(Num(-180, 180)),
    "amenities": Arr(Str(r"^[A-Z0-9_]+$")),
    "images": Arr(IMAGE, max_items=20),
    "seller": SELLER,
    "contactPreference": Str(enum=CONTACT_PREFERENCE),
    "publishedAt": DATETIME, "updatedAt": DATETIME, "expiresAt": Nullable(DATETIME),
}, forbid=PUBLIC_FORBID + ("viewCount", "ownerId"))
SEO_DETAIL = Check(Check(_SEO_DETAIL, _address_rule, "address projection"), _detail_slug_rule, "slug")

GONE_INFO = Obj(required={
    "code": Const("listing_gone"), "ref": REF, "slug": SLUG, "status": Str(enum=GONE_STATUSES),
    "closedAt": DATETIME, "citySlug": SLUG, "localityUrlSlug": Nullable(SLUG),
    "listingType": Str(enum=LISTING_TYPES), "propertyType": Str(enum=PROPERTY_TYPES),
    "bedrooms": Nullable(Int(min=0)),
}, forbid=PUBLIC_FORBID)

_RESOLVE_BASE = {"id": UUID, "ref": REF, "slug": SLUG, "citySlug": SLUG, "localityUrlSlug": Nullable(SLUG),
                 "listingType": Str(enum=LISTING_TYPES), "propertyType": Str(enum=PROPERTY_TYPES),
                 "bedrooms": Nullable(Int(min=0))}
RESOLVE_LIVE = Obj(required={"state": Const("LIVE"), **_RESOLVE_BASE}, forbid=("closedAt",))
RESOLVE_GONE = Obj(required={"state": Const("GONE"), **_RESOLVE_BASE, "status": Str(enum=GONE_STATUSES),
                             "closedAt": DATETIME})

PUBLIC_DETAIL = Check(Obj(required={
    "id": UUID, "ref": REF, "slug": SLUG, "citySlug": SLUG, "localityUrlSlug": Nullable(SLUG),
    "title": Str(), "status": Const("ACTIVE"), "listingType": Str(enum=LISTING_TYPES),
    "propertyType": Str(enum=PROPERTY_TYPES), "price": MONEY, "city": Str(), "images": Arr(Obj(required={"url": URL})),
    "seller": SELLER,
}, forbid=PUBLIC_FORBID + ("ownerId",)), _address_rule, "address projection")

VIEWER = Obj(required={"own": Bool()}, closed=True)

MINE_ITEM = Obj(required={"id": UUID, "ref": REF, "slug": SLUG, "citySlug": SLUG, "title": Str(),
                          "status": Str(enum=STATUSES), "updatedAt": DATETIME})
PAGE = {"page": Int(min=0), "size": Int(min=1, max=100), "totalElements": Int(min=0), "totalPages": Int(min=0),
        "hasNext": Bool()}


def _mine_order(v):
    items = v.get("content") or []
    keys = [(i.get("updatedAt") or "", i.get("id") or "") for i in items]
    return None if keys == sorted(keys, reverse=True) else "items not ordered by updatedAt desc, id desc"


MINE_PAGE = Check(Obj(required={"content": Arr(MINE_ITEM), **PAGE}), _mine_order, "order")

SITEMAP_INDEX = Obj(required={
    "shardSize": Const(10000),
    "shards": Arr(Obj(required={"shard": Int(min=0), "count": Int(min=1), "lastModified": DATETIME})),
})
SITEMAP_SHARD = Obj(required={
    "shard": Int(min=0),
    "items": Arr(Obj(required={
        "ref": REF, "slug": SLUG, "propertyType": Str(enum=PROPERTY_TYPES), "listingType": Str(enum=LISTING_TYPES),
        "sellerType": Str(enum=SELLER_TYPES), "lastModified": DATETIME, "images": Arr(URL, max_items=5),
    }, forbid=PUBLIC_FORBID), min_items=1),
})

PUBLISH_WARNING = problem("publish_warning", 422).extend(required={
    "warnings": Arr(Obj(required={"code": Str(enum=("PRICE_OUTLIER",))}, optional={"median": MONEY}), min_items=1)})

LISTING_FIELD_CODES = [
    ("city", "unknown_city"), ("pincode", "pincode_city_mismatch"), ("images[0].mediaId", "media_not_ready"),
    ("images[0].mediaId", "media_not_owned"), ("images", "too_many_images"), ("images[0].url", "image_host_not_allowed"),
    ("reraId", "project_rera_required"), ("description", "contact_details_in_text"),
    ("title", "duplicate_own_listing"),
]

SHAPES = {
    "SeoListingDetail": SEO_DETAIL,
    "GoneInfo": GONE_INFO,
    "ListingResolveLive": RESOLVE_LIVE,
    "ListingResolveGone": RESOLVE_GONE,
    "PublicListingDetail": PUBLIC_DETAIL,
    "ListingViewer": VIEWER,
    "MineListingPage": MINE_PAGE,
    "SitemapListingIndex": SITEMAP_INDEX,
    "SitemapListingShard": SITEMAP_SHARD,
    "PublishWarning": PUBLISH_WARNING,
}
for _f, _code in LISTING_FIELD_CODES:
    SHAPES[f"validation:{_f}={_code}"] = field_problem([(_f, _code)])

SEO_CACHE = "public, max-age=60, s-maxage=300, stale-while-revalidate=600"


def seo_detail(key, *, visibility, seller, phone_verified=False, agency=None, images=1, contact="PHONE_AND_ENQUIRY",
               title=None, description=None):
    lid, ref, t, cslug, lslug, stype, lt, pt, bhk, price, carpet, _ = LISTINGS[key]
    c, l = city(cslug), locality(lslug)
    lat, lon = (12.9352, 77.6245) if cslug == "bengaluru" else (19.0596, 72.8295)
    places = 2 if visibility == "PRIVATE" else 3
    commercial = pt in ("OFFICE", "SHOP")
    return {
        "id": lid, "ref": ref, "slug": slug_of(key), "status": "ACTIVE", "listingType": lt, "propertyType": pt,
        "title": title or t,
        "description": description or f"A {t.lower()} with good light, close to shops, schools and public transport.",
        "price": price, "pricePerSqft": round(price / carpet, 2) if carpet else None,
        "maintenanceMonthly": 3000 if lt == "RENT" else None, "securityDeposit": price * 3 if lt == "RENT" else None,
        "priceNegotiable": False, "availableFrom": "2027-01-01",
        "bedrooms": bhk, "bathrooms": None if commercial else (bhk or 1), "balconies": None if commercial else 1,
        "furnishing": None if commercial else "SEMI_FURNISHED",
        "carpetAreaSqft": carpet, "builtUpAreaSqft": int(carpet * 1.15), "floorNumber": 1, "totalFloors": 4,
        "ageYears": 5, "facing": "EAST", "possessionStatus": "READY_TO_MOVE",
        "tenantPreference": None if lt == "SALE" or commercial else "ANY", "reraId": None,
        "city": {"slug": c[0], "name": c[1], "state": c[2]},
        "locality": {"slug": l[0], "urlSlug": l[1], "name": l[2]},
        "addressVisibility": visibility,
        "addressLine": "188, 5th Cross, 6th Block" if visibility == "PUBLIC" else None,
        "pincode": "560034" if cslug == "bengaluru" else "400050",
        "latitude": round(lat, places), "longitude": round(lon, places),
        "amenities": ["LIFT", "PARKING"],
        "images": [{"url": f"https://img.nivas.example/m/{ref}-{i}/1600.jpg", "caption": None, "width": 1200,
                    "height": 800, "position": i, "og": f"https://img.nivas.example/m/{ref}-{i}/og.jpg"}
                   for i in range(images)],
        "seller": {"displayName": "Priya S." if seller == "OWNER" else "Ravi K.", "type": seller,
                   "phoneVerified": phone_verified,
                   "agencyName": agency[0] if agency else None, "reraNumber": agency[1] if agency else None,
                   "reraState": agency[2] if agency else None},
        "contactPreference": contact,
        "publishedAt": "2026-12-10T09:00:00Z", "updatedAt": "2026-12-16T14:06:43Z",
        "expiresAt": "2027-03-10T09:00:00Z",
    }


def _etag(ref, v=3, places=7, seller=2):
    # B1-W1-5: the listing, places and seller versions, so a locality rename or seller change is not a stale 304
    return {"ETag": f'W/"{ref}-v{v}-p{places}-s{seller}"', "Last-Modified": "Wed, 16 Dec 2026 14:06:43 GMT", "Cache-Control": SEO_CACHE}


def _gone_info():
    lid, ref, t, cslug, lslug, stype, lt, pt, bhk, *_ = LISTINGS["GONE"]
    return {"code": "listing_gone", "ref": ref, "slug": slug_of("GONE"), "status": "RENTED",
            "closedAt": "2026-12-14T10:00:00Z", "citySlug": cslug, "localityUrlSlug": locality(lslug)[1],
            "listingType": lt, "propertyType": pt, "bedrooms": bhk}


def _resolve(key, state="LIVE"):
    lid, ref, t, cslug, lslug, stype, lt, pt, bhk, *_ = LISTINGS[key]
    d = {"state": state, "id": lid, "ref": ref, "slug": slug_of(key), "citySlug": cslug,
         "localityUrlSlug": locality(lslug)[1] if lslug else None, "listingType": lt, "propertyType": pt,
         "bedrooms": bhk}
    if state == "GONE":
        d.update({"status": "RENTED", "closedAt": "2026-12-14T10:00:00Z"})
    return d


def _fixtures():
    F = {}
    live = seo_detail("LIVE", visibility="PRIVATE", seller="OWNER", phone_verified=True)  # revealed (DEC-64)
    F["seo.listing.live"] = fx("SeoListingDetail", 200, live, path="/api/v1/seo/listings/k7m2x9qa",
                               headers=_etag("k7m2x9qa"), state="LIVE")
    F["seo.listing.not-modified"] = fx("NoBody", 304, None, path="/api/v1/seo/listings/k7m2x9qa",
                                       req_headers={"If-None-Match": 'W/"k7m2x9qa-v3-p7-s2"'}, headers=_etag("k7m2x9qa"))
    F["seo.listing.rent-owner"] = fx("SeoListingDetail", 200,
                                     seo_detail("RENT2", visibility="PRIVATE", seller="OWNER", phone_verified=True,
                                                images=3), path="/api/v1/seo/listings/p2rnt7km",
                                     headers=_etag("p2rnt7km"), state="LIVE")
    F["seo.listing.agent-public"] = fx("SeoListingDetail", 200,
                                       seo_detail("AGENT", visibility="PUBLIC", seller="AGENT", phone_verified=True,
                                                  agency=("Southside Homes", "PRM/KA/RERA/1251/309/AG/180223/001234",
                                                          "Karnataka")),
                                       path="/api/v1/seo/listings/a9entp4b", headers=_etag("a9entp4b"),
                                       state="AGENT_PUBLIC_ADDRESS")
    F["seo.listing.script-title"] = fx("SeoListingDetail", 200,
                                       seo_detail("SCRIPT", visibility="PRIVATE", seller="OWNER",
                                                  description="Line one </script><script>alert(2)</script> & more"),
                                       path="/api/v1/seo/listings/x5scr1pt", headers=_etag("x5scr1pt"),
                                       state="SCRIPT_TITLE", notes="title/description contain </script>: JSON-LD must escape")
    F["seo.listing.office"] = fx("SeoListingDetail", 200,
                                 seo_detail("OFFICE", visibility="PUBLIC", seller="AGENT",
                                            agency=("Southside Homes", "PRM/KA/RERA/1251/309/AG/180223/001234",
                                                    "Karnataka")),
                                 path="/api/v1/seo/listings/0ff1cesp", headers=_etag("0ff1cesp"),
                                 state="OFFICE", notes="commercial detail pages are noindex (PD-D7)")
    F["seo.listing.enquiries-only"] = fx("SeoListingDetail", 200,
                                         seo_detail("HEBBAL2", visibility="PRIVATE", seller="OWNER",
                                                    contact="ENQUIRY_ONLY"),
                                         path="/api/v1/seo/listings/h3bba12x", headers=_etag("h3bba12x"),
                                         state="ENQUIRY_ONLY")
    F["seo.listing.gone"] = fx("GoneInfo", 410, _gone_info(), path="/api/v1/seo/listings/g0nerntd",
                               headers={"Cache-Control": "public, max-age=300"}, state="GONE")
    F["seo.listing.unknown"] = err("listing_not_found", 404, "No listing with ref zzzzzzzz",
                                   path="/api/v1/seo/listings/zzzzzzzz", state="NOT_FOUND")
    F["seo.listing.malformed"] = err("invalid_parameter", 400, "Not a listing ref", path="/api/v1/seo/listings/NOT-A-REF")
    F["seo.resolve.live"] = fx("ListingResolveLive", 200, _resolve("LIVE"), path="/api/v1/seo/listings/resolve",
                               query={"ref": "k7m2x9qa"}, headers={"Cache-Control": "public, max-age=60"})
    F["seo.resolve.by-id"] = fx("ListingResolveLive", 200, _resolve("LIVE"), path="/api/v1/seo/listings/resolve",
                                query={"id": LISTINGS["LIVE"][0]}, headers={"Cache-Control": "public, max-age=60"})
    F["seo.resolve.gone"] = fx("ListingResolveGone", 200, _resolve("GONE", "GONE"),
                               path="/api/v1/seo/listings/resolve", query={"ref": "g0nerntd"},
                               headers={"Cache-Control": "public, max-age=60"}, state="GONE")
    F["seo.resolve.unknown"] = err("listing_not_found", 404, "No listing with ref zzzzzzzz",
                                   path="/api/v1/seo/listings/resolve", query={"ref": "zzzzzzzz"})
    F["seo.resolve.malformed"] = err("invalid_parameter", 400, "ref or id is required",
                                     path="/api/v1/seo/listings/resolve", query={"ref": "NOT-A-REF"})
    pub = {k: v for k, v in live.items() if k not in ("city", "locality")}
    pub.update({"city": "Bengaluru", "citySlug": "bengaluru", "localityUrlSlug": "koramangala",
                "locality": {"slug": "bengaluru-koramangala", "name": "Koramangala"}})
    F["properties.detail"] = fx("PublicListingDetail", 200, pub, path=f"/api/v1/properties/{LISTINGS['LIVE'][0]}",
                                headers={"Cache-Control": "public, max-age=60"})
    F["properties.detail.not-active"] = err("not_found", 404, "Listing was not found",
                                            path=f"/api/v1/properties/{LISTINGS['GONE'][0]}",
                                            notes="existing code; non-ACTIVE is 404 on this endpoint")
    F["properties.views"] = fx("NoBody", 204, None, method="POST", path=f"/api/v1/properties/{LISTINGS['LIVE'][0]}/views",
                               req_headers={"X-Viewer-Id": "3f0c6a2e-8d1b-4a51-9f7e-1c2d3e4f5a6b"})
    F["properties.views.unknown"] = err("listing_not_found", 404, "Listing was not found", method="POST",
                                        path="/api/v1/properties/00000000-0000-4000-8000-000000000000/views")
    F["properties.views.rate-limited"] = err("rate_limited", 429, "Too many requests. Try again in 30 seconds.",
                                             method="POST", path=f"/api/v1/properties/{LISTINGS['LIVE'][0]}/views",
                                             headers={"Retry-After": "30"})
    F["properties.viewer"] = fx("ListingViewer", 200, {"own": False}, auth="U",
                                path=f"/api/v1/properties/{LISTINGS['LIVE'][0]}/viewer", headers=NO_STORE)
    F["properties.viewer.anonymous"] = err("unauthenticated", 401, "Sign in to continue",
                                           path=f"/api/v1/properties/{LISTINGS['LIVE'][0]}/viewer")
    mine_items = []
    for i, key in enumerate(["RENT2", "LIVE"]):
        lid, ref, t, cslug, *_ = LISTINGS[key]
        mine_items.append({"id": lid, "ref": ref, "slug": slug_of(key), "citySlug": cslug, "title": t,
                           "status": "ACTIVE", "updatedAt": f"2026-12-16T1{4 - i}:00:00Z", "city": city(cslug)[1]})
    F["properties.mine"] = fx("MineListingPage", 200, {"content": mine_items, "page": 0, "size": 20,
                                                       "totalElements": 2, "totalPages": 1, "hasNext": False},
                              path="/api/v1/properties/mine", auth="S", headers=NO_STORE)
    F["properties.mine.size-too-big"] = err("invalid_parameter", 400, "size must be at most 100",
                                            path="/api/v1/properties/mine", query={"size": 101}, auth="S")
    for f, code in LISTING_FIELD_CODES:
        F[f"listing.create.{code}"] = fx(
            f"validation:{f}={code}", 400,
            problem_body(400, "validation_failed", "Some fields need attention",
                         [{"field": f, "code": code, "message": code.replace("_", " ")}]),
            method="POST", path="/api/v1/properties", auth="S",
            notes="field name is qa1's reading; the code is the contract")
    F["listing.create.publish-warning"] = fx(
        "PublishWarning", 422,
        problem_body(422, "publish_warning", "The price is far from similar homes",
                     warnings=[{"code": "PRICE_OUTLIER", "median": 52000}]),
        method="POST", path="/api/v1/properties", auth="S")
    # §3.3 sitemap feed
    active = ["LIVE", "RENT2", "AGENT", "SCRIPT", "OFFICE", "TAKEOVER", "P2", "P3", "P4", "HEBBAL2", "R1"]
    items = []
    for key in active:
        lid, ref, t, cslug, lslug, stype, lt, pt, *_ = LISTINGS[key]
        items.append({"ref": ref, "slug": slug_of(key), "propertyType": pt, "listingType": lt, "sellerType": stype,
                      "lastModified": "2026-12-16T14:06:43Z",
                      "images": [f"https://img.nivas.example/m/{ref}-0/1600.jpg"]})
    F["sitemap.listings.index"] = fx("SitemapListingIndex", 200, {"shardSize": 10000, "shards": [
        {"shard": 0, "count": len(items), "lastModified": "2026-12-16T14:06:43Z"}]},
                                     path="/api/v1/seo/sitemap/listings", headers={"Cache-Control": "public, max-age=900"})
    F["sitemap.listings.shard0"] = fx("SitemapListingShard", 200, {"shard": 0, "items": items},
                                      path="/api/v1/seo/sitemap/listings/0",
                                      headers={"Cache-Control": "public, max-age=900"})
    F["sitemap.listings.missing-shard"] = err("shard_not_found", 404, "No such shard",
                                              path="/api/v1/seo/sitemap/listings/9999")
    for key in active:
        if key != "LIVE":
            F[f"seo.resolve.live.{LISTINGS[key][1]}"] = fx(
                "ListingResolveLive", 200, _resolve(key), path="/api/v1/seo/listings/resolve",
                query={"ref": LISTINGS[key][1]}, headers={"Cache-Control": "public, max-age=60"},
                notes="every sitemap item resolves LIVE")
    return F


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def c_seo_live(ctx, a):
    ref = ctx.live_ref()
    r = ctx.get(f"/seo/listings/{ref}")
    a.status(r, 200)
    a.shape(r, SEO_DETAIL)
    a.no_pii(r)
    a.no_exponent(r)
    a.cache(r, SEO_CACHE)
    a.header(r, "ETag", rf'^W/"{ref}-v\d+-p\d+-s\d+"$')  # B1-W1-5
    a.header(r, "Last-Modified")
    a.conditional_304(ctx, r, f"/seo/listings/{ref}")


def c_seo_side_effect_free(ctx, a):
    ref = ctx.live_ref()
    lid = ctx.live_listing().get("id")
    before = ctx.get(f"/seo/listings/{ref}")
    a.status(before, 200)
    for _ in range(3):
        ctx.get(f"/seo/listings/{ref}")
    after = ctx.get(f"/seo/listings/{ref}")
    a.that(before.headers.get("ETag") == after.headers.get("ETag"),
           "ETag changed after plain reads: the SEO detail is not side-effect free")
    a.note(f"listing {lid}")


def c_seo_gone(ctx, a):
    ref = ctx.need_gone_ref()
    r = ctx.get(f"/seo/listings/{ref}")
    a.status(r, 410)
    a.shape(r, GONE_INFO)
    a.cache(r, "public, max-age=300")


def c_seo_unknown(ctx, a):
    a.problem(ctx.get("/seo/listings/zzzzzzzz"), 404, "listing_not_found")


def c_seo_malformed(ctx, a):
    a.problem(ctx.get("/seo/listings/NOT-A-REF"), 400, "invalid_parameter")


def c_resolve_ref(ctx, a):
    ref = ctx.live_ref()
    r = ctx.get("/seo/listings/resolve", {"ref": ref})
    a.status(r, 200)
    a.shape(r, RESOLVE_LIVE)
    a.cache(r, "public, max-age=60")
    if r.json and isinstance(r.json, dict):
        r2 = ctx.get("/seo/listings/resolve", {"id": r.json.get("id")})
        a.status(r2, 200)
        a.that((r2.json or {}).get("ref") == ref, "resolve by id returns a different ref than resolve by ref")


def c_resolve_gone(ctx, a):
    ref = ctx.need_gone_ref()
    r = ctx.get("/seo/listings/resolve", {"ref": ref})
    a.status(r, 200)
    a.shape(r, RESOLVE_GONE)


def c_resolve_unknown(ctx, a):
    a.problem(ctx.get("/seo/listings/resolve", {"ref": "zzzzzzzz"}), 404, "listing_not_found")


def c_resolve_malformed(ctx, a):
    a.problem(ctx.get("/seo/listings/resolve", {"ref": "NOT-A-REF"}), 400, "invalid_parameter")


def c_public_detail(ctx, a):
    item = ctx.live_listing()
    r = ctx.get(f"/properties/{item['id']}")
    a.status(r, 200)
    a.no_pii(r)
    a.shape(r, PUBLIC_DETAIL)
    a.no_exponent(r)
    a.cache(r, "public, max-age=60")


def c_public_detail_404(ctx, a):
    r = ctx.get("/properties/00000000-0000-4000-8000-000000000000")
    a.status(r, 404)


def c_views_bot(ctx, a):
    item = ctx.live_listing()
    r = ctx.request("POST", f"/properties/{item['id']}/views",
                    headers={"X-Viewer-Id": "qa1-contract-viewer", "User-Agent": "Mozilla/5.0 (compatible; Googlebot/2.1)"})
    a.status(r, 204)
    a.note("bot user agent: accepted and not counted (count not observable here; covered by the IT)")


def c_views_unknown(ctx, a):
    r = ctx.request("POST", "/properties/00000000-0000-4000-8000-000000000000/views",
                    headers={"X-Viewer-Id": "qa1-contract-viewer", "User-Agent": "Mozilla/5.0 (compatible; Googlebot/2.1)"})
    a.problem(r, 404, "listing_not_found")


def c_viewer_anon(ctx, a):
    item = ctx.live_listing()
    r = ctx.get(f"/properties/{item['id']}/viewer")
    a.status(r, 401)


def c_viewer_seeker(ctx, a):
    item = ctx.live_listing()
    r = ctx.get(f"/properties/{item['id']}/viewer", auth="seeker")
    a.status(r, 200)
    a.shape(r, VIEWER)
    a.that((r.json or {}).get("own") is False, "a seeker's view of someone else's listing must be own=false")
    a.cache(r, "private, no-store")


def c_mine(ctx, a):
    r = ctx.get("/properties/mine", {"size": 25}, auth="owner")
    a.status(r, 200)
    a.shape(r, MINE_PAGE)
    a.cache(r, "private, no-store")


def c_mine_size(ctx, a):
    r = ctx.get("/properties/mine", {"size": 101}, auth="owner")
    a.status(r, 400)


def c_sitemap(ctx, a):
    r = ctx.get("/seo/sitemap/listings")
    a.status(r, 200)
    a.shape(r, SITEMAP_INDEX)
    a.cache(r, "public, max-age=900")
    shards = dig(r.json, "shards", default=[]) or []
    if not shards:
        a.fail("no shards although there are ACTIVE listings")
        return
    first = shards[0]
    r2 = ctx.get(f"/seo/sitemap/listings/{first['shard']}")
    a.status(r2, 200)
    a.shape(r2, SITEMAP_SHARD)
    a.no_pii(r2)
    a.cache(r2, "public, max-age=900")
    items = (r2.json or {}).get("items") or []
    a.that(len(items) == first.get("count"), f"shard count {first.get('count')} != {len(items)} items")
    for it in items[:5]:
        rr = ctx.get("/seo/listings/resolve", {"ref": it.get("ref")})
        a.that(rr.status == 200 and (rr.json or {}).get("state") == "LIVE",
               f"sitemap item {it.get('ref')} does not resolve LIVE ({rr.status})")


def c_sitemap_missing(ctx, a):
    a.problem(ctx.get("/seo/sitemap/listings/9999"), 404, "shard_not_found")


CHECKS = [
    LiveCheck("3.2.seo-detail-live", "SEO detail: shape, no PII, cache headers, ETag, 304", c_seo_live),
    LiveCheck("3.2.seo-detail-side-effect-free", "SEO detail reads do not change the ETag", c_seo_side_effect_free),
    LiveCheck("3.2.seo-detail-gone", "closed listing -> 410 GoneInfo, max-age=300", c_seo_gone),
    LiveCheck("3.2.seo-detail-unknown", "unknown ref -> 404 listing_not_found", c_seo_unknown),
    LiveCheck("3.2.seo-detail-malformed", "malformed ref -> 400 invalid_parameter", c_seo_malformed),
    LiveCheck("3.2.seo-resolve-live", "resolve by ref and by id -> LIVE", c_resolve_ref),
    LiveCheck("3.2.seo-resolve-gone", "resolve a closed listing -> GONE with status, closedAt", c_resolve_gone),
    LiveCheck("3.2.seo-resolve-unknown", "resolve unknown -> 404 listing_not_found", c_resolve_unknown),
    LiveCheck("3.2.seo-resolve-malformed", "resolve malformed -> 400 invalid_parameter", c_resolve_malformed),
    LiveCheck("3.2.public-detail", "GET /properties/{id}: no owner/phone, seller, ref, slug, cache", c_public_detail),
    LiveCheck("3.2.public-detail-unknown", "GET /properties/{unknown} -> 404", c_public_detail_404),
    LiveCheck("3.2.views-beacon-bot", "POST /views with a bot UA -> 204", c_views_bot),
    LiveCheck("3.2.views-beacon-unknown", "POST /views on unknown id -> 404 listing_not_found", c_views_unknown),
    LiveCheck("3.2.viewer-anonymous", "GET /viewer anonymous -> 401", c_viewer_anon),
    LiveCheck("3.2.viewer-seeker", "GET /viewer as seeker -> {own:false}, private", c_viewer_seeker),
    LiveCheck("3.2.mine-order", "GET /properties/mine: ref/slug/citySlug, updatedAt desc, private", c_mine),
    LiveCheck("3.2.mine-size-cap", "GET /properties/mine?size=101 -> 400", c_mine_size),
    LiveCheck("3.3.sitemap-feed", "sitemap index + shard: shape, cache, counts, items resolve LIVE", c_sitemap),
    LiveCheck("3.3.sitemap-missing-shard", "empty shard -> 404 shard_not_found", c_sitemap_missing),
]
for _c in CHECKS:
    _c.section = SECTION if _c.id.startswith("3.2") else "3.3"
