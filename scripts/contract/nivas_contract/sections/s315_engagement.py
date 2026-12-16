"""§3.15 Saved searches, alerts, compare (engagement-service, be3) and §3.16 notifications (be3)."""

from __future__ import annotations

from .. import tokens
from ..runner import LiveCheck
from ..schema import Arr, Bool, Check, Const, Int, Nullable, Obj, Str
from .common import DATETIME, FIXED_IAT, MONEY, NO_STORE, REF, SLUG, TOKEN, URL, UUID, err, fx, promo_token
from .data import LISTINGS, PLACEMENT_IDS, USER_IDS, slug_of

SECTION = "3.15"
TITLE = "Saved searches, alerts, compare, notifications"
FILE = "3.15-engagement-notifications.json"

FREQ = ("INSTANT", "DAILY", "WEEKLY", "OFF")
SAVED_SEARCH = Obj(required={"id": UUID, "name": Str(), "criteria": Obj(), "alertFrequency": Str(enum=FREQ),
                             "channels": Obj(required={"email": Bool(), "inApp": Bool()})})
SAVED_SEARCHES = Arr(SAVED_SEARCH)
UNSUB_PREVIEW = Obj(required={"searchName": Str(), "scopes": Arr(Str(enum=("SEARCH", "ALL")), min_items=1)},
                    forbid=("email", "userId"))
UNSUB_REQ = Obj(required={"token": TOKEN, "scope": Str(enum=("SEARCH", "ALL"))}, closed=True)
INAPP_PROMOTION = Obj(required={
    "surface": Const("ALERT_EMAIL"), "creativeSlot": Str(r"^alert_inapp_\d+$"), "impressionToken": TOKEN,
    "listing": Obj(required={"id": UUID, "ref": REF, "slug": SLUG, "title": Str(), "price": MONEY,
                             "bedrooms": Nullable(Int(min=0)), "localityName": Nullable(Str()), "city": Str(),
                             "coverImageUrl": Nullable(URL)}, forbid=("phone", "email", "ownerId"))})
NOTIFICATION = Obj(required={"id": UUID, "template": Str(), "title": Str(), "body": Str(), "createdAt": DATETIME},
                   optional={"link": Nullable(Str()), "read": Bool(), "readAt": Nullable(DATETIME),
                             "promotion": INAPP_PROMOTION})
NOTIFICATIONS = Obj(required={"content": Arr(NOTIFICATION), "page": Int(min=0), "size": Int(min=1),
                              "totalElements": Int(min=0), "totalPages": Int(min=0), "hasNext": Bool()})
CATEGORY_KEYS = ("ALERTS", "LISTING_UPDATES", "TIPS_AND_OFFERS", "TRANSACTIONAL", "SECURITY")


def _prefs_rule(v):
    keys = [c.get("key") for c in v.get("categories", [])]
    if sorted(keys) != sorted(CATEGORY_KEYS):
        return f"categories {keys} != {list(CATEGORY_KEYS)}"
    for c in v.get("categories", []):
        if c.get("key") in ("TRANSACTIONAL", "SECURITY") and c.get("locked") is not True:
            return f"{c.get('key')} must be locked"
    return None


PREFS = Check(Obj(required={"categories": Arr(Obj(required={
    "key": Str(enum=CATEGORY_KEYS), "locked": Bool()},
    optional={"email": Nullable(Bool()), "inApp": Nullable(Bool()), "sms": Nullable(Bool()),
              "whatsapp": Nullable(Bool())}))}), _prefs_rule, "categories")
COMPARE = Arr(Obj(required={"id": UUID}, forbid=("phone", "email", "owner", "ownerId", "sellerPhone")))

SHAPES = {"SavedSearches": SAVED_SEARCHES, "SavedSearch": SAVED_SEARCH, "UnsubscribePreview": UNSUB_PREVIEW,
          "UnsubscribeRequest": UNSUB_REQ, "Notifications": NOTIFICATIONS, "NotificationPreferences": PREFS,
          "Compare": COMPARE}


def _unsub_token(scope="SEARCH"):
    return tokens.sign("unsub", {"sid": "5a7e0000-0000-4000-8000-000000000001", "uid": USER_IDS["seeker"],
                                 "cat": "ALERTS", "sc": scope}, iat=FIXED_IAT)


def _fixtures():
    F = {}
    ss = {"id": "5a7e0000-0000-4000-8000-000000000001", "name": "2 BHK rent Bengaluru",
          "criteria": {"city": "bengaluru", "listingType": "RENT", "bedrooms": 2},
          "alertFrequency": "DAILY", "channels": {"email": True, "inApp": True}, "createdAt": "2026-12-01T10:00:00Z"}
    F["saved-searches.list"] = fx("SavedSearches", 200, [ss, dict(ss, id="5a7e0000-0000-4000-8000-000000000002",
                                                                  name="Bengaluru", criteria={"city": "bengaluru"},
                                                                  alertFrequency="OFF",
                                                                  channels={"email": False, "inApp": True})],
                                  path="/api/v1/saved-searches", auth="U", headers=NO_STORE,
                                  notes="city-only criteria allowed (F-22)")
    F["saved-searches.create"] = fx("SavedSearch", 201, ss, method="POST", path="/api/v1/saved-searches", auth="U",
                                    req={k: ss[k] for k in ("name", "criteria", "alertFrequency", "channels")})
    tok = _unsub_token()
    F["unsubscribe.preview"] = fx("UnsubscribePreview", 200, {"searchName": "2 BHK rent Bengaluru",
                                                              "scopes": ["SEARCH", "ALL"]},
                                  path="/api/v1/saved-searches/unsubscribe/preview", query={"t": tok})
    F["unsubscribe.preview.invalid_token"] = err("invalid_token", 400, "This link has expired",
                                                 path="/api/v1/saved-searches/unsubscribe/preview",
                                                 query={"t": "v1.bad.token"})
    F["unsubscribe"] = fx("NoBody", 204, None, method="POST", path="/api/v1/saved-searches/unsubscribe",
                          req={"token": tok, "scope": "ALL"})
    F["unsubscribe"]["requestShape"] = "UnsubscribeRequest"
    F["unsubscribe.one-click"] = fx("NoBody", 204, None, method="POST",
                                    path="/api/v1/saved-searches/unsubscribe/one-click", query={"t": tok},
                                    req={"List-Unsubscribe": "One-Click"},
                                    notes="form-encoded body List-Unsubscribe=One-Click (RFC 8058)")
    F["admin.alerts.run"] = fx("NoBody", 202, None, method="POST", path="/api/v1/admin/alerts/run",
                               query={"frequency": "DAILY"}, auth="A", notes="404 when NIVAS_ENV=production")
    F["admin.alerts.run.forbidden"] = err("forbidden", 403, "You do not have access to this resource", method="POST",
                                          path="/api/v1/admin/alerts/run", query={"frequency": "DAILY"}, auth="U")
    F["compare"] = fx("Compare", 200, [{"id": LISTINGS["RENT2"][0], "title": LISTINGS["RENT2"][2], "price": 63500},
                                       {"id": LISTINGS["AGENT"][0], "title": LISTINGS["AGENT"][2], "price": 48000}],
                      path="/api/v1/compare", query={"ids": f"{LISTINGS['RENT2'][0]},{LISTINGS['AGENT'][0]}"})
    # §3.16
    r1 = LISTINGS["R1"]
    inapp = promo_token(PLACEMENT_IDS["A1"], "ALERT_EMAIL", r1[0], "", 1, "INAPP")
    note = {"id": "40710000-0000-4000-8000-000000000001", "template": "saved_search.alert",
            "title": "3 new homes for 2 BHK rent Bengaluru", "body": "New homes match your search.",
            "link": "/saved-searches", "read": False, "createdAt": "2026-12-16T08:00:00Z",
            "promotion": {"surface": "ALERT_EMAIL", "creativeSlot": "alert_inapp_1", "impressionToken": inapp,
                          "listing": {"id": r1[0], "ref": r1[1], "slug": slug_of("R1"), "title": r1[2],
                                      "price": r1[9], "bedrooms": r1[8], "localityName": "Koramangala",
                                      "city": "Bengaluru", "coverImageUrl": f"https://img.nivas.example/m/{r1[1]}/640.jpg"}}}
    F["notifications"] = fx("Notifications", 200, {"content": [note, {k: v for k, v in note.items()
                                                                      if k != "promotion"} | {
        "id": "40710000-0000-4000-8000-000000000002", "template": "lead.enquiry_sent", "title": "Enquiry sent",
        "body": "We sent your enquiry to the owner.", "link": None}],
        "page": 0, "size": 20, "totalElements": 2, "totalPages": 1, "hasNext": False},
        path="/api/v1/notifications", auth="U", headers=NO_STORE)
    prefs = {"categories": [
        {"key": "ALERTS", "email": True, "inApp": True, "sms": None, "whatsapp": False, "locked": False},
        {"key": "LISTING_UPDATES", "email": True, "inApp": True, "sms": None, "whatsapp": False, "locked": False},
        {"key": "TIPS_AND_OFFERS", "email": False, "inApp": True, "sms": None, "whatsapp": False, "locked": False},
        {"key": "TRANSACTIONAL", "email": True, "inApp": True, "sms": True, "whatsapp": False, "locked": True},
        {"key": "SECURITY", "email": True, "inApp": True, "sms": True, "whatsapp": False, "locked": True}]}
    F["notifications.preferences"] = fx("NotificationPreferences", 200, prefs, path="/api/v1/notifications/preferences",
                                        auth="U", headers=NO_STORE)
    F["notifications.preferences.put"] = fx("NotificationPreferences", 200, prefs, method="PUT",
                                            path="/api/v1/notifications/preferences", auth="U", req=prefs)
    F["notifications.preferences.unsubscribe"] = fx(
        "NoBody", 204, None, method="POST", path="/api/v1/notifications/preferences/unsubscribe",
        req={"token": tokens.sign("unsub", {"uid": USER_IDS["seeker"], "cat": "LISTING_UPDATES"}, iat=FIXED_IAT)})
    F["notifications.sms-status"] = fx("NoBody", 204, None, method="POST", path="/api/v1/notifications/sms/status",
                                       query={"t": tokens.sign("smscb", {"d": "de11e000-0000-4000-8000-000000000001"},
                                                               iat=FIXED_IAT)},
                                       req={"SmsSid": "qa1fixture", "Status": "delivered"},
                                       notes="form body; 204 always, updates only with a valid smscb token")
    return F


FIXTURES = _fixtures()


def c_saved(ctx, a):
    r = ctx.get("/saved-searches", auth="seeker")
    a.status(r, 200)
    a.shape(r, SAVED_SEARCHES)
    a.cache(r, "private, no-store")


def c_unsub_invalid(ctx, a):
    a.problem(ctx.get("/saved-searches/unsubscribe/preview", {"t": "v1.qa1.notatoken"}), 400, "invalid_token")


def c_unsub_forged(ctx, a):
    t = _unsub_token()
    body, sig = t.rsplit(".", 1)
    forged = f"{body}.{'A' if sig[0] != 'A' else 'B'}{sig[1:]}"
    a.problem(ctx.get("/saved-searches/unsubscribe/preview", {"t": forged}), 400, "invalid_token")


def c_alerts_run_seeker(ctx, a):
    a.problem(ctx.request("POST", "/admin/alerts/run", query={"frequency": "DAILY"}, auth="seeker"), 403, "forbidden")


def c_compare(ctx, a):
    items = ctx.summaries(city="bengaluru", listingType="RENT")
    if len(items) < 2:
        a.fail("need two live listings to compare")
        return
    r = ctx.get("/compare", {"ids": f"{items[0]['id']},{items[1]['id']}"})
    a.status(r, 200)
    a.no_pii(r)
    if isinstance(r.json, list):
        a.shape(r, COMPARE)
    else:
        a.shape((r.json or {}).get("listings", r.json), COMPARE, "listings")


def c_notifications(ctx, a):
    r = ctx.get("/notifications", {"size": 5}, auth="seeker")
    a.status(r, 200)
    a.shape(r, NOTIFICATIONS)
    a.cache(r, "private, no-store")


def c_prefs(ctx, a):
    r = ctx.get("/notifications/preferences", auth="seeker")
    a.status(r, 200)
    a.shape(r, PREFS)
    a.cache(r, "private, no-store")


def c_sms_status(ctx, a):
    r = ctx.request("POST", "/notifications/sms/status", query={"t": "v1.qa1.notatoken"},
                    form={"SmsSid": "qa1-contract", "Status": "delivered"})
    a.status(r, 204)


CHECKS = [
    LiveCheck("3.15.saved-searches", "saved searches carry alertFrequency and channels; private", c_saved),
    LiveCheck("3.15.unsubscribe-preview-invalid", "unsubscribe preview with garbage -> 400 invalid_token",
              c_unsub_invalid),
    LiveCheck("3.15.unsubscribe-preview-forged", "unsubscribe preview with a forged token -> 400 invalid_token",
              c_unsub_forged),
    LiveCheck("3.15.admin-alerts-run-seeker", "admin alerts run as seeker -> 403", c_alerts_run_seeker, writes=True),
    LiveCheck("3.15.compare-no-pii", "compare payload has no seller phone or email", c_compare),
    LiveCheck("3.16.notifications", "notifications page shape (promotion block optional); private", c_notifications),
    LiveCheck("3.16.preferences", "notification preferences: five categories, locked ones", c_prefs),
    LiveCheck("3.16.sms-status-always-204", "SMS status callback with a bad token -> 204", c_sms_status),
]
for _c in CHECKS:
    _c.section = _c.id.split(".")[0] + "." + _c.id.split(".")[1]
