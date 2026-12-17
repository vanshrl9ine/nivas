"""§3.13 Listings: media, reports, moderation, internal contact (listing-service, be1)."""

from __future__ import annotations

from ..runner import LiveCheck, NotRun
from ..schema import Arr, Bool, Check, Const, Int, Nullable, Obj, Str
from .common import (ADDRESS_VISIBILITY, CONTACT_PREFERENCE, DATETIME, REF, STATUSES, URL, UUID, ZERO_ID, err, fx)
from .data import LISTINGS, USER_IDS

SECTION = "3.13"
TITLE = "Media, reports, moderation, internal contact"
FILE = "3.13-listing-ops.json"

REPORT_REASONS = ("ALREADY_GONE", "WRONG_PRICE", "WRONG_PHOTOS_OR_LOCATION", "AGENT_AS_OWNER",
                  "FRAUD_ADVANCE_PAYMENT", "OFFENSIVE", "OTHER")
TAKEDOWN_REASONS = ("FRAUD", "MISLEADING", "DUPLICATE", "PROHIBITED_CONTENT", "AGENT_AS_OWNER", "LEGAL_REQUEST",
                    "OTHER")
MEDIA_CONFIG = Obj(required={
    "enabled": Bool(), "maxBytes": Int(min=1), "minWidth": Int(min=1), "minHeight": Int(min=1),
    "maxPerListing": Const(20), "types": Arr(Str(enum=("image/jpeg", "image/png", "image/webp")), min_items=1)},
    forbid=("bucket", "endpoint", "accessKey", "secretKey"))
UPLOAD_CREATED = Obj(required={
    "uploadId": UUID,
    "upload": Obj(required={"method": Const("PUT"), "url": URL,
                            "headers": Obj(required={"Content-Type": Str(enum=("image/jpeg", "image/png", "image/webp"))})}),
    "expiresAt": DATETIME})
UPLOAD_QUEUED = Obj(required={"status": Const("QUEUED")}, closed=True)


def _upload_status_rule(v):
    if v.get("status") == "READY" and not v.get("image"):
        return "READY upload must carry image"
    if v.get("status") == "REJECTED" and not v.get("reason"):
        return "REJECTED upload must carry a reason"
    return None


UPLOAD_STATUS = Check(Obj(required={
    "status": Str(enum=("PENDING", "QUEUED", "READY", "REJECTED")),
    "reason": Nullable(Str(enum=("unsupported_type", "too_small", "too_many_pixels", "corrupt"))),
    "width": Nullable(Int(min=1)), "height": Nullable(Int(min=1)),
    "image": Nullable(Obj(required={
        "url": Str(r"^https?://\S+/m/[0-9a-f-]{36}/1600\.jpg$"),
        "srcset": Obj(required={k: Str(rf"/{k}\.jpg$") for k in ("320", "640", "1024", "1600")}, closed=True),
        "og": Str(r"/og\.jpg$")})),
}), _upload_status_rule, "status")
REPORT_REQ = Obj(required={"reason": Str(enum=REPORT_REASONS)},
                 optional={"details": Str(max_len=500), "reporterId": UUID}, closed=True)
QUEUE_ITEM = Obj(required={
    "listing": Obj(required={"id": UUID, "ref": REF, "title": Str(), "status": Str(enum=STATUSES), "city": Str()}),
    "openReports": Int(min=0), "reasons": Arr(Obj(required={"reason": Str(enum=REPORT_REASONS), "count": Int(min=1)})),
    "oldestReportAt": Nullable(DATETIME), "acknowledgedAt": Nullable(DATETIME), "overdue": Bool(),
    "flags": Arr(Obj(required={"code": Str(), "detail": Nullable(Str())})),
    "dueBy": Obj(required={"ack24h": Nullable(DATETIME), "resolve15d": Nullable(DATETIME)})})
QUEUE_PAGE = Obj(required={"content": Arr(QUEUE_ITEM), "page": Int(min=0), "size": Int(min=1),
                           "totalElements": Int(min=0), "totalPages": Int(min=0), "hasNext": Bool()})
TAKEDOWN_REQ = Obj(required={"reasonCode": Str(enum=TAKEDOWN_REASONS), "note": Str()}, closed=True)
ADMIN_LISTING = Obj(required={"id": UUID, "status": Str(enum=STATUSES)})
AUDIT = Arr(Obj(required={"at": DATETIME, "adminId": UUID,
                          "action": Str(),
                          "reasonCode": Nullable(Str()), "note": Nullable(Str())}))
REPORT_ADMIN_PAGE = Obj(required={"content": Arr(Obj(required={
    "id": UUID, "listingId": UUID, "reason": Str(enum=REPORT_REASONS), "status": Str(), "createdAt": DATETIME},
    forbid=("reporterEmail", "reporterPhone"))), "page": Int(min=0), "size": Int(min=1),
    "totalElements": Int(min=0), "totalPages": Int(min=0), "hasNext": Bool()})
INTERNAL_CONTACT = Obj(required={
    "ownerId": UUID, "status": Str(enum=STATUSES), "contactPreference": Str(enum=CONTACT_PREFERENCE),
    "addressVisibility": Str(enum=ADDRESS_VISIBILITY), "addressLine": Nullable(Str()),
    "pincode": Nullable(Str(r"^\d{6}$"))}, closed=True)

SHAPES = {"MediaConfig": MEDIA_CONFIG, "UploadCreated": UPLOAD_CREATED, "UploadQueued": UPLOAD_QUEUED,
          "UploadStatus": UPLOAD_STATUS, "ReportRequest": REPORT_REQ, "ModerationQueue": QUEUE_PAGE,
          "TakedownRequest": TAKEDOWN_REQ, "AdminListing": ADMIN_LISTING, "ModerationAudit": AUDIT,
          "ListingReportsPage": REPORT_ADMIN_PAGE, "InternalListingContact": INTERNAL_CONTACT}

UPLOAD_ID = "3ed1a000-0000-4000-8000-000000000001"
LIVE_ID = LISTINGS["LIVE"][0]


def _fixtures():
    F = {}
    F["media.config"] = fx("MediaConfig", 200, {"enabled": False, "maxBytes": 10485760, "minWidth": 800,
                                                "minHeight": 600, "maxPerListing": 20,
                                                "types": ["image/jpeg", "image/png", "image/webp"]},
                           path="/api/v1/media/config", headers={"Cache-Control": "public, max-age=300"})
    F["media.config.enabled"] = fx("MediaConfig", 200, {"enabled": True, "maxBytes": 10485760, "minWidth": 800,
                                                        "minHeight": 600, "maxPerListing": 20,
                                                        "types": ["image/jpeg", "image/png", "image/webp"]},
                                   path="/api/v1/media/config", headers={"Cache-Control": "public, max-age=300"},
                                   state="MEDIA_ENABLED")
    F["media.upload"] = fx("UploadCreated", 201, {
        "uploadId": UPLOAD_ID,
        "upload": {"method": "PUT", "url": f"http://localhost:9000/nivas-uploads/incoming/{UPLOAD_ID}?X-Amz-Signature=…",
                   "headers": {"Content-Type": "image/jpeg"}},
        "expiresAt": "2026-12-16T15:05:00Z"}, method="POST", path="/api/v1/media/uploads", auth="S",
        req={"contentType": "image/jpeg", "sizeBytes": 2400000})
    for code, status in [("unsupported_type", 400), ("file_too_large", 400), ("upload_quota", 429),
                         ("uploads_disabled", 503)]:
        F[f"media.upload.{code}"] = err(code, status, code.replace("_", " "), method="POST",
                                        path="/api/v1/media/uploads", auth="S")
    F["media.complete"] = fx("UploadQueued", 202, {"status": "QUEUED"}, method="POST",
                             path=f"/api/v1/media/uploads/{UPLOAD_ID}/complete", auth="owner")
    F["media.complete.upload_missing"] = err("upload_missing", 409, "Nothing was uploaded", method="POST",
                                             path=f"/api/v1/media/uploads/{UPLOAD_ID}/complete", auth="owner")
    base = f"https://img.nivas.example/m/{UPLOAD_ID}"
    F["media.status.ready"] = fx("UploadStatus", 200, {
        "status": "READY", "reason": None, "width": 4000, "height": 3000,
        "image": {"url": f"{base}/1600.jpg", "srcset": {k: f"{base}/{k}.jpg" for k in ("320", "640", "1024", "1600")},
                  "og": f"{base}/og.jpg"}}, path=f"/api/v1/media/uploads/{UPLOAD_ID}", auth="owner")
    F["media.status.rejected"] = fx("UploadStatus", 200, {"status": "REJECTED", "reason": "too_small", "width": 640,
                                                          "height": 480, "image": None},
                                    path="/api/v1/media/uploads/3ed1a000-0000-4000-8000-000000000002", auth="owner")
    # reports
    F["report.accepted"] = fx("NoBody", 202, None, method="POST", path=f"/api/v1/properties/{LIVE_ID}/reports",
                              req={"reason": "FRAUD_ADVANCE_PAYMENT", "details": "Asked for a deposit before a visit",
                                   "reporterId": "2e90a7c1-5b8d-4e3f-a1c2-d3e4f5a6b7c8"})
    F["report.accepted"]["requestShape"] = "ReportRequest"
    F["report.already_reported"] = err("already_reported", 409, "You reported this listing already", method="POST",
                                       path=f"/api/v1/properties/{LIVE_ID}/reports")
    F["report.rate_limited"] = err("rate_limited", 429, "Too many reports", method="POST",
                                   path=f"/api/v1/properties/{LIVE_ID}/reports", headers={"Retry-After": "3600"})
    F["report.unknown"] = err("listing_not_found", 404, "This listing is no longer available", method="POST",
                              path=f"/api/v1/properties/{ZERO_ID}/reports")
    F["report.not_active"] = err("listing_not_found", 404, "This listing is no longer available", method="POST",
                                 path=f"/api/v1/properties/{LISTINGS['GONE'][0]}/reports")
    F["admin.listing-reports"] = fx("ListingReportsPage", 200, {"content": [
        {"id": "4e90a000-0000-4000-8000-000000000001", "listingId": LIVE_ID, "reason": "FRAUD_ADVANCE_PAYMENT",
         "status": "OPEN", "createdAt": "2026-12-16T12:00:00Z", "details": "Asked for a deposit before a visit"}],
        "page": 0, "size": 20, "totalElements": 1, "totalPages": 1, "hasNext": False},
        path="/api/v1/admin/listing-reports", query={"status": "OPEN", "page": 0}, auth="A")
    # moderation
    F["moderation.queue"] = fx("ModerationQueue", 200, {"content": [{
        "listing": {"id": LIVE_ID, "ref": "k7m2x9qa", "title": LISTINGS["LIVE"][2], "status": "ACTIVE",
                    "city": "Bengaluru"},
        "openReports": 2, "reasons": [{"reason": "FRAUD_ADVANCE_PAYMENT", "count": 2}],
        "oldestReportAt": "2026-12-15T09:00:00Z", "acknowledgedAt": None, "overdue": True,
        "flags": [{"code": "PRICE_OUTLIER", "detail": "Median 1.2 crore"}],
        "dueBy": {"ack24h": "2026-12-16T09:00:00Z", "resolve15d": "2026-12-30T09:00:00Z"}}],
        "page": 0, "size": 20, "totalElements": 1, "totalPages": 1, "hasNext": False},
        path="/api/v1/admin/moderation/queue", query={"type": "REPORTS", "page": 0}, auth="A")
    F["moderation.queue.forbidden"] = err("forbidden", 403, "You do not have access to this resource",
                                          path="/api/v1/admin/moderation/queue", query={"type": "REPORTS"}, auth="U")
    F["moderation.acknowledge"] = fx("NoBody", 204, None, method="POST",
                                     path=f"/api/v1/admin/listings/{LIVE_ID}/acknowledge", auth="A")
    F["moderation.takedown"] = fx("AdminListing", 200, {"id": LIVE_ID, "status": "ARCHIVED"}, method="POST",
                                  path=f"/api/v1/admin/listings/{LIVE_ID}/takedown", auth="A",
                                  req={"reasonCode": "FRAUD", "note": "Deposit before visit, confirmed"},
                                  notes="200 body is not spelled out in §3.13; {id, status} is qa1's reading")
    F["moderation.takedown"]["requestShape"] = "TakedownRequest"
    F["moderation.restore"] = fx("AdminListing", 200, {"id": LIVE_ID, "status": "ACTIVE"}, method="POST",
                                 path=f"/api/v1/admin/listings/{LIVE_ID}/restore", auth="A")
    F["moderation.dismiss"] = fx("NoBody", 204, None, method="POST",
                                 path=f"/api/v1/admin/listings/{LIVE_ID}/reports/dismiss", auth="A",
                                 req={"note": "Checked: price is right"})
    F["moderation.audit"] = fx("ModerationAudit", 200, [
        {"at": "2026-12-16T10:00:00Z", "adminId": USER_IDS["admin"], "action": "ACKNOWLEDGE", "reasonCode": None,
         "note": None},
        {"at": "2026-12-16T11:00:00Z", "adminId": USER_IDS["admin"], "action": "TAKEDOWN", "reasonCode": "FRAUD",
         "note": "Deposit before visit, confirmed"}],
        path="/api/v1/admin/moderation/audit", query={"listingId": LIVE_ID, "page": 0}, auth="A")
    F["admin.expiry-job"] = fx("NoBody", 202, None, method="POST", path="/api/v1/admin/listings/jobs/expiry/run",
                               auth="A", notes="404 when NIVAS_ENV=production")
    F["internal.listing-contact"] = fx("InternalListingContact", 200, {
        "ownerId": USER_IDS["owner"], "status": "ACTIVE", "contactPreference": "PHONE_AND_ENQUIRY",
        "addressVisibility": "PRIVATE", "addressLine": "188, 5th Cross, 6th Block", "pincode": "560034"},
        path=f"/internal/listings/{LIVE_ID}/contact", auth="service", private=True)
    F["internal.listing-contact.unknown"] = err("not_found", 404, "No such listing",
                                                path="/internal/listings/00000000-0000-4000-8000-000000000000/contact",
                                                auth="service")
    return F


FIXTURES = _fixtures()


def c_media_config(ctx, a):
    r = ctx.get("/media/config")
    a.status(r, 200)
    a.shape(r, MEDIA_CONFIG)
    a.cache(r, "public, max-age=300")


def c_upload_anon(ctx, a):
    r = ctx.request("POST", "/media/uploads", body={"contentType": "image/jpeg", "sizeBytes": 1000})
    a.status(r, 401)


def c_upload_seeker(ctx, a):
    if (ctx.get("/media/config").json or {}).get("enabled") is False and not ctx.fixture_refs:
        raise NotRun("photo uploads are off on this stack (503 uploads_disabled comes before the role check)")
    r = ctx.request("POST", "/media/uploads", body={"contentType": "image/heic", "sizeBytes": 1000}, auth="seeker")
    a.status(r, 403)


def c_report_unknown(ctx, a):
    r = ctx.request("POST", "/properties/00000000-0000-4000-8000-000000000000/reports", body={"reason": "OTHER"})
    a.problem(r, 404, "listing_not_found")


def c_queue_seeker(ctx, a):
    a.problem(ctx.get("/admin/moderation/queue", {"type": "REPORTS"}, auth="seeker"), 403, "forbidden")


def c_queue_anon(ctx, a):
    a.status(ctx.get("/admin/moderation/queue", {"type": "REPORTS"}), 401)


def c_takedown_seeker(ctx, a):
    r = ctx.request("POST", "/admin/listings/00000000-0000-4000-8000-000000000000/takedown",
                    body={"reasonCode": "OTHER", "note": "qa1 contract check"}, auth="seeker")
    a.problem(r, 403, "forbidden")


def c_audit_seeker(ctx, a):
    a.problem(ctx.get("/admin/moderation/audit", {"listingId": "00000000-0000-4000-8000-000000000000"}, auth="seeker"),
              403, "forbidden")


def c_reports_admin_seeker(ctx, a):
    a.problem(ctx.get("/admin/listing-reports", {"status": "OPEN"}, auth="seeker"), 403, "forbidden")


def c_internal_contact(ctx, a):
    a.status(ctx.get("/internal/listings/00000000-0000-4000-8000-000000000000/contact"), 404)


CHECKS = [
    LiveCheck("3.13.media-config", "GET /media/config: shape, no storage details, cache", c_media_config),
    LiveCheck("3.13.media-upload-anonymous", "presign anonymous -> 401", c_upload_anon),
    LiveCheck("3.13.media-upload-seeker", "presign as a seeker (not a seller) -> 403", c_upload_seeker),
    LiveCheck("3.13.report-unknown-listing", "report an unknown listing -> 404 listing_not_found", c_report_unknown),
    LiveCheck("3.13.moderation-queue-seeker", "moderation queue as seeker -> 403 forbidden", c_queue_seeker),
    LiveCheck("3.13.moderation-queue-anonymous", "moderation queue anonymous -> 401", c_queue_anon),
    LiveCheck("3.13.takedown-seeker", "takedown as seeker -> 403 forbidden", c_takedown_seeker),
    LiveCheck("3.13.audit-seeker", "moderation audit as seeker -> 403 forbidden", c_audit_seeker),
    LiveCheck("3.13.listing-reports-seeker", "admin listing reports as seeker -> 403 forbidden", c_reports_admin_seeker),
    LiveCheck("3.13.internal-contact-not-at-edge", "/internal/listings/{id}/contact is 404 at the gateway",
              c_internal_contact),
]
for _c in CHECKS:
    _c.section = SECTION
