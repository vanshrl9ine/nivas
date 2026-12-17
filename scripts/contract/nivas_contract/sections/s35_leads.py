"""§3.5 Contact reveal; §3.6 lead counts and enquiries (lead-service, be3)."""

from __future__ import annotations

from ..runner import LiveCheck, NotRun
from ..schema import E164_IN_RE, Arr, Bool, Const, Int, MapOf, Nullable, Obj, Str
from .common import (DATETIME, MONEY, NO_STORE, REF, SELLER_TYPES, SLUG, TOKEN, URL, UUID, ZERO_ID, err, fx,
                     problem, promo_token)
from .data import LISTINGS, PLACEMENT_IDS, city, locality, slug_of

SECTION = "3.5"
TITLE = "Contact reveal, lead counts and enquiries"
FILE = "3.5-leads.json"

REVEAL = Obj(required={
    "phone": Str(E164_IN_RE), "displayPhone": Str(r"^\+91 \d{5} \d{5}$"),
    "whatsappUrl": Str(r"^https://wa\.me/91\d{10}$"),
    "seller": Obj(required={"displayName": Str(), "type": Str(enum=SELLER_TYPES)}, forbid=("email", "id")),
    "address": Nullable(Obj(required={"line": Str(), "pincode": Str(r"^\d{6}$")})),
    "revealedAt": DATETIME,
}, forbid=("email", "ownerId"))
COUNTS = MapOf(Obj(required={"total": Int(min=0), "new": Int(min=0)}, closed=True), max_keys=50)
ENQUIRY = Obj(required={
    "id": UUID, "type": Str(enum=("ENQUIRY", "CONTACT_REVEAL")), "createdAt": DATETIME,
    "message": Nullable(Str()),
    "listing": Obj(required={"id": UUID, "ref": REF, "slug": SLUG, "title": Str(), "live": Bool(), "city": Str(),
                             "localityName": Nullable(Str()), "price": MONEY, "coverImageUrl": Nullable(URL)}),
    "revealedPhone": Nullable(Str(E164_IN_RE)),
})
ENQUIRIES = Arr(ENQUIRY)
LEAD_CREATED = Obj(required={"id": UUID}, optional={"deduplicated": Bool(), "verificationToken": TOKEN})
LEAD_DEDUP = Obj(required={"id": UUID, "deduplicated": Const(True)})
OTP_ACCEPTED = Obj(required={"resendAfterSeconds": Int(min=1)}, closed=True)
CRM_LEAD = Obj(required={"id": UUID, "propertyId": UUID, "status": Str(), "createdAt": DATETIME,
                         "phoneVerified": Bool(), "source": Str(enum=("ENQUIRY", "CONTACT_REVEAL"))})
CRM_PAGE = Obj(required={"content": Arr(CRM_LEAD), "page": Int(min=0), "size": Int(min=1),
                         "totalElements": Int(min=0), "totalPages": Int(min=0), "hasNext": Bool()})

SHAPES = {
    "ContactReveal": REVEAL,
    "LeadCounts": COUNTS,
    "MyEnquiries": ENQUIRIES,
    "LeadCreated": LEAD_CREATED,
    "LeadDeduplicated": LEAD_DEDUP,
    "LeadOtpAccepted": OTP_ACCEPTED,
    "CrmLeadPage": CRM_PAGE,
    "problem:rate_limited+retry": problem("rate_limited", 429),
}

LIVE_ID = LISTINGS["LIVE"][0]
TOO_MANY_IDS = ",".join(f"00000000-0000-4000-8000-{n:012d}" for n in range(51))  # 51 ids, one over the cap
RENT2_ID = LISTINGS["RENT2"][0]


def _fixtures():
    F = {}
    base = f"/api/v1/properties/{LIVE_ID}/contact-reveal"
    reveal = {"phone": "+919000000001", "displayPhone": "+91 90000 00001", "whatsappUrl": "https://wa.me/919000000001",
              "seller": {"displayName": "Priya S.", "type": "OWNER"},
              "address": {"line": "188, 5th Cross, 6th Block", "pincode": "560034"},
              "revealedAt": "2026-12-16T15:00:00Z"}
    # DEC-64: every successful reveal is of a seller whose phone is OTP-verified (seller.phoneVerified on the SEO
    # detail of LIVE, RENT2, AGENT and P2 is true); an unverified seller is 403 seller_enquiries_only below.
    verified = "the seller's phone is OTP-verified (DEC-64)"
    F["reveal.ok.private-address"] = fx("ContactReveal", 200, reveal, method="POST", path=base, auth="U",
                                        headers=NO_STORE, private=True,
                                        notes=f"{verified}; fake number from the reserved 90000 0000x test range")
    pub = dict(reveal, address=None, seller={"displayName": "Ravi K.", "type": "AGENT"})
    F["reveal.ok.public-address"] = fx("ContactReveal", 200, pub, method="POST",
                                       path=f"/api/v1/properties/{LISTINGS['AGENT'][0]}/contact-reveal", auth="U",
                                       headers=NO_STORE, private=True, notes=verified)
    tok = promo_token(PLACEMENT_IDS["P2"], "LOCALITY_TOP", LISTINGS["P2"][0], "bengaluru-koramangala", 1)
    F["reveal.ok.with-promotion"] = fx("ContactReveal", 200, dict(reveal, address=None), method="POST",
                                       path=f"/api/v1/properties/{LISTINGS['P2'][0]}/contact-reveal", auth="U",
                                       req={"promotionToken": tok}, headers=NO_STORE, private=True, notes=verified)
    for code, status, detail in [
        ("unauthenticated", 401, "Sign in to see the number"),
        ("phone_verification_required", 403, "Verify your phone number to see the seller's number"),
        ("seller_enquiries_only", 403, "This seller takes enquiries only"),
        ("listing_not_found", 404, "This listing is no longer available"),
        ("own_listing", 409, "This is your own listing"),
        ("temporarily_unavailable", 503, "Please try again in a minute"),
    ]:
        path = base if code != "seller_enquiries_only" else f"/api/v1/properties/{LISTINGS['HEBBAL2'][0]}/contact-reveal"
        if code == "listing_not_found":
            path = f"/api/v1/properties/{ZERO_ID}/contact-reveal"  # unknown, or not ACTIVE
        F[f"reveal.{code}"] = err(code, status, detail, method="POST", path=path,
                                  auth=None if code == "unauthenticated" else "U")
    F["reveal.seller_enquiries_only"]["notes"] = "F-46: the listing is ENQUIRY_ONLY"
    # DEC-64: a seller whose phone is not OTP-verified is enquiries-only: no number, no quota, no lead, no address.
    F["reveal.seller_enquiries_only.unverified-seller"] = err(
        "seller_enquiries_only", 403, "This seller takes enquiries only", method="POST",
        path=f"/api/v1/properties/{LISTINGS['SCRIPT'][0]}/contact-reveal", auth="U",
        notes="DEC-64: the seller's phone is not verified (seller.phoneVerified false on its SEO detail)")
    F["reveal.rate_limited"] = fx("problem:rate_limited+retry", 429,
                                  err("rate_limited", 429, "You have seen 10 numbers this hour", path=base)["response"]["body"],
                                  method="POST", path=base, auth="U", headers={"Retry-After": "1800"})
    # §3.6
    F["leads.counts"] = fx("LeadCounts", 200, {RENT2_ID: {"total": 0, "new": 0}, LIVE_ID: {"total": 3, "new": 1}},
                           path="/api/v1/leads/counts", query={"propertyIds": f"{RENT2_ID},{LIVE_ID}"}, auth="owner",
                           headers=NO_STORE)
    F["leads.counts.too-many"] = err("invalid_parameter", 400, "At most 50 ids", path="/api/v1/leads/counts",
                                     query={"propertyIds": TOO_MANY_IDS}, auth="owner")
    F["leads.create"] = fx("LeadCreated", 201, {"id": "1ead0000-0000-4000-8000-000000000001",
                                                "verificationToken": _leadverify()},
                           method="POST", path=f"/api/v1/properties/{RENT2_ID}/leads",
                           req={"name": "Test Seeker", "phone": "+919000000002", "message": "Is it available?",
                                "promotionToken": None, "otpCode": "123456"}, private=True)
    F["leads.create.deduplicated"] = fx("LeadDeduplicated", 200, {"id": "1ead0000-0000-4000-8000-000000000001",
                                                                  "deduplicated": True},
                                        method="POST", path=f"/api/v1/properties/{RENT2_ID}/leads", auth="U")
    F["leads.create.otp_required"] = err("otp_required", 400, "Confirm your number with the code we send",
                                         method="POST", path=f"/api/v1/properties/{RENT2_ID}/leads")
    F["leads.otp"] = fx("LeadOtpAccepted", 202, {"resendAfterSeconds": 30}, method="POST",
                        path=f"/api/v1/properties/{RENT2_ID}/leads/otp", req={"phone": "+919000000002"})
    F["leads.otp.sms_unavailable"] = err("sms_unavailable", 503, "We can't send codes right now", method="POST",
                                         path=f"/api/v1/properties/{RENT2_ID}/leads/otp")
    F["leads.otp.rate_limited"] = err("rate_limited", 429, "Too many codes", method="POST",
                                      path=f"/api/v1/properties/{RENT2_ID}/leads/otp", headers={"Retry-After": "3600"})
    lid, ref, title, cslug, lslug, *_ = LISTINGS["RENT2"]
    gid, gref, gtitle, *_ = LISTINGS["GONE"]
    F["me.enquiries"] = fx("MyEnquiries", 200, [
        {"id": "1ead0000-0000-4000-8000-000000000002", "type": "CONTACT_REVEAL", "createdAt": "2026-12-16T15:00:00Z",
         "message": None, "listing": {"id": lid, "ref": ref, "slug": slug_of("RENT2"), "title": title, "live": True,
                                      "city": "Bengaluru", "localityName": "Koramangala", "price": 63500,
                                      "coverImageUrl": f"https://img.nivas.example/m/{ref}/640.jpg"},
         "revealedPhone": "+919000000001"},
        {"id": "1ead0000-0000-4000-8000-000000000003", "type": "ENQUIRY", "createdAt": "2026-12-14T09:00:00Z",
         "message": "Is it still available?",
         "listing": {"id": gid, "ref": gref, "slug": slug_of("GONE"), "title": gtitle, "live": False,
                     "city": "Bengaluru", "localityName": "Koramangala", "price": 52000, "coverImageUrl": None},
         "revealedPhone": None}],
        path="/api/v1/me/enquiries", auth="U", headers=NO_STORE, private=True)
    F["leads.crm"] = fx("CrmLeadPage", 200, {"content": [
        {"id": "1ead0000-0000-4000-8000-000000000001", "propertyId": RENT2_ID, "propertyTitle": title,
         "name": "Test Seeker", "phone": "+919000000002", "email": None, "message": "Is it available?",
         "status": "NEW", "createdAt": "2026-12-16T15:00:00Z", "phoneVerified": True, "source": "ENQUIRY"}],
        "page": 0, "size": 20, "totalElements": 1, "totalPages": 1, "hasNext": False},
        path="/api/v1/leads", auth="owner", headers=NO_STORE, private=True)
    return F


def _leadverify():
    from .. import tokens
    from .common import FIXED_IAT
    import hashlib
    return tokens.sign("leadverify", {"ph": hashlib.sha256(b"+919000000002").hexdigest()[:32]}, iat=FIXED_IAT)


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def c_reveal_anon(ctx, a):
    item = ctx.live_listing()
    a.problem(ctx.request("POST", f"/properties/{item['id']}/contact-reveal"), 401, "unauthenticated")


def c_reveal_unknown(ctx, a):
    if not ctx.user("seeker").get("phoneVerified") and not ctx.fixture_refs:
        # The phone check comes first: an unverified seeker meets 403 phone_verification_required for any id.
        raise NotRun("the seeker account needs a verified phone, or the check meets phone_verification_required")
    r = ctx.request("POST", f"/properties/{ZERO_ID}/contact-reveal", auth="seeker")
    a.problem(r, 404, "listing_not_found")


def c_reveal_unverified(ctx, a):
    me = ctx.user("seeker")
    if me.get("phoneVerified"):
        raise NotRun("the seeker account has a verified phone; a reveal would create a lead (run with --write)")
    item = ctx.live_listing()
    r = ctx.request("POST", f"/properties/{item['id']}/contact-reveal", auth="seeker")
    a.problem(r, 403, "phone_verification_required")


def c_reveal_unverified_seller(ctx, a):
    """DEC-64 (UAT-239): a live listing whose seller has no verified phone -> 403 seller_enquiries_only."""
    if not ctx.user("seeker").get("phoneVerified") and not ctx.fixture_refs:
        raise NotRun("the seeker account needs a verified phone, or the check meets phone_verification_required")
    target = LISTINGS["SCRIPT"][0] if ctx.fixture_refs else None
    if not target:
        hits = ctx.get("/search", {"size": 30}).json or {}
        for item in (hits.get("results") or {}).get("content") or hits.get("content") or []:
            ref = item.get("ref") if isinstance(item, dict) else None
            detail = ctx.get(f"/seo/listings/{ref}").json if ref else None
            seller = (detail or {}).get("seller") or {}
            if seller.get("phoneVerified") is False and (detail or {}).get("contactPreference") != "ENQUIRY_ONLY":
                target = item.get("id")
                break
    if not target:
        raise NotRun("no live listing of a seller with an unverified phone among the first 30 results")
    r = ctx.request("POST", f"/properties/{target}/contact-reveal", auth="seeker")
    a.problem(r, 403, "seller_enquiries_only")
    a.that(not (r.json or {}).get("phone") and not (r.json or {}).get("address"), "the refusal carries contact data")


def _owned_ids(ctx) -> list:
    """Every listing id the owner account has, paging /properties/mine to the end (qa2 request, wave 0 #3)."""
    ids, page = [], 0
    while page < 50:
        r = ctx.get("/properties/mine", {"size": 100, "page": page}, auth="owner")
        body = r.json if isinstance(r.json, dict) else {}
        ids += [i.get("id") for i in (body.get("content") or []) if isinstance(i, dict) and i.get("id")]
        if r.status != 200 or not body.get("hasNext"):
            break
        page += 1
    return ids


def c_counts(ctx, a):
    owned = _owned_ids(ctx)
    if not owned:
        raise NotRun("the owner account has no listings")
    ids = owned[:5]
    r = ctx.get("/leads/counts", {"propertyIds": ",".join(ids)}, auth="owner")
    a.status(r, 200)
    a.shape(r, COUNTS)
    a.cache(r, "private, no-store")
    # A live listing the owner does not have, judged against all of their listings, not the first page.
    others = [i for i in ctx.summaries() if i.get("id") and i.get("id") not in set(owned)]
    if others:
        other = others[0]["id"]
        r2 = ctx.get("/leads/counts", {"propertyIds": other}, auth="owner")
        if r2.status == 200:
            a.that(other not in (r2.json or {}), "counts include a listing the caller does not own")


def c_counts_cap(ctx, a):
    r = ctx.get("/leads/counts", {"propertyIds": TOO_MANY_IDS}, auth="owner")
    a.status(r, 400)


def c_me_enquiries(ctx, a):
    r = ctx.get("/me/enquiries", auth="seeker")
    a.status(r, 200)
    a.shape(r, ENQUIRIES)
    a.cache(r, "private, no-store")


def c_crm(ctx, a):
    r = ctx.get("/leads", {"size": 5}, auth="owner")
    a.status(r, 200)
    a.shape(r, CRM_PAGE)
    a.cache(r, "private, no-store")


CHECKS = [
    LiveCheck("3.5.reveal-anonymous", "reveal anonymous -> 401 unauthenticated", c_reveal_anon),
    LiveCheck("3.5.reveal-unknown", "reveal unknown listing -> 404 listing_not_found", c_reveal_unknown),
    LiveCheck("3.5.reveal-unverified-seller", "reveal of a seller with an unverified phone -> 403 "
              "seller_enquiries_only (DEC-64)", c_reveal_unverified_seller, writes=True),
    LiveCheck("3.5.reveal-unverified-phone", "reveal with an unverified phone -> 403 phone_verification_required",
              c_reveal_unverified),
    LiveCheck("3.6.lead-counts", "GET /leads/counts: shape, own ids only, private", c_counts),
    LiveCheck("3.6.lead-counts-cap", "GET /leads/counts with 51 ids -> 400", c_counts_cap),
    LiveCheck("3.6.me-enquiries", "GET /me/enquiries: plain array, listing block, private", c_me_enquiries),
    LiveCheck("3.6.crm-lead-fields", "GET /leads items gain phoneVerified and source", c_crm),
]
for _c in CHECKS:
    _c.section = _c.id[:3]
