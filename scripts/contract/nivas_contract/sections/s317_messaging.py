"""§3.17 Internal messaging contracts (be3): OTP send, SMS provider request, email headers, template catalogue."""

from __future__ import annotations

from ..runner import LiveCheck
from ..schema import E164_IN_RE, Arr, Obj, OneOf, Str
from .common import err, fx

SECTION = "3.17"
TITLE = "Internal messaging: OTP, SMS, email, templates"
FILE = "3.17-messaging.json"

OTP_REQ = Obj(required={
    "purpose": Str(enum=("SIGN_IN", "VERIFY_PHONE", "LEAD_CONTACT")),
    "channel": Str(enum=("SMS", "EMAIL", "WHATSAPP")),
    "address": Str(), "code": Str(r"^\d{6}$"), "dedupeKey": Str()}, closed=True)

TEMPLATES = [
    # id, producer (ticket), channels, category
    ("otp.sign_in", "otp (BE3-07)", ["SMS", "EMAIL", "WHATSAPP"], "TRANSACTIONAL"),
    ("otp.verify_phone", "otp (BE3-07)", ["SMS", "EMAIL", "WHATSAPP"], "TRANSACTIONAL"),
    ("otp.lead_contact", "otp (BE3-07)", ["SMS", "EMAIL", "WHATSAPP"], "TRANSACTIONAL"),
    ("auth.password_reset_email", "identity (BE3-02)", ["EMAIL"], "TRANSACTIONAL"),
    ("auth.password_reset_sms", "identity (BE3-02)", ["SMS"], "TRANSACTIONAL"),
    ("auth.email_verify", "identity (BE3-16)", ["EMAIL"], "TRANSACTIONAL"),
    ("auth.welcome", "identity (BE3-16)", ["EMAIL"], "TRANSACTIONAL"),
    ("auth.password_changed", "identity (BE3-16)", ["EMAIL"], "SECURITY"),
    ("auth.contact_changed", "identity (BE3-16)", ["EMAIL"], "SECURITY"),
    ("lead.new", "lead (BE3-04)", ["IN_APP", "EMAIL", "SMS", "WHATSAPP"], "TRANSACTIONAL"),
    ("lead.contact_revealed", "lead (BE3-04)", ["IN_APP", "EMAIL", "SMS", "WHATSAPP"], "TRANSACTIONAL"),
    ("lead.enquiry_sent", "lead (BE3-17)", ["IN_APP", "EMAIL"], "TRANSACTIONAL"),
    ("saved_search.alert", "engagement (BE3-10)", ["IN_APP", "EMAIL"], "ALERTS"),
    ("shortlist.price_drop", "engagement (BE3-19)", ["IN_APP", "EMAIL"], "ALERTS"),
    ("listing.live", "listing (BE1-19)", ["IN_APP", "EMAIL"], "LISTING_UPDATES"),
    ("listing.expiring", "listing (BE1-19)", ["IN_APP", "EMAIL"], "LISTING_UPDATES"),
    ("listing.expired", "listing (BE1-19)", ["IN_APP", "EMAIL"], "LISTING_UPDATES"),
    ("moderation.takedown", "listing (BE1-15)", ["IN_APP", "EMAIL"], "TRANSACTIONAL"),
    ("moderation.report_outcome", "listing (BE1-15)", ["IN_APP"], "TRANSACTIONAL"),
    ("moderation.report_received", "listing (BE1-11)", ["IN_APP"], "TRANSACTIONAL"),
    ("billing.receipt", "monetization (BE2-19)", ["EMAIL", "IN_APP"], "TRANSACTIONAL"),
    ("billing.plan_expiring", "monetization (BE2-22)", ["EMAIL", "IN_APP"], "LISTING_UPDATES"),
    ("billing.quota_reached", "monetization (BE2-22)", ["EMAIL", "IN_APP"], "LISTING_UPDATES"),
    ("billing.boost_started", "monetization (BE2-22)", ["EMAIL", "IN_APP"], "LISTING_UPDATES"),
    ("billing.boost_ended", "monetization (BE2-22)", ["EMAIL", "IN_APP"], "LISTING_UPDATES"),
    ("billing.refund_issued", "monetization (BE2-19)", ["EMAIL", "IN_APP"], "TRANSACTIONAL"),
    ("seller.weekly_digest", "analytics (BE2-28)", ["EMAIL"], "LISTING_UPDATES"),
]
TEMPLATE_ALIASES = {"saved-search.alert": "saved_search.alert"}
TEMPLATE_IDS = [t[0] for t in TEMPLATES]
TEMPLATE_CATALOGUE = Arr(Obj(required={
    "id": Str(r"^[a-z_]+\.[a-z_]+$"), "producer": Str(),
    "channels": Arr(Str(enum=("SMS", "EMAIL", "WHATSAPP", "IN_APP")), min_items=1),
    "category": Str(enum=("TRANSACTIONAL", "SECURITY", "ALERTS", "LISTING_UPDATES", "TIPS_AND_OFFERS"))}),
    min_items=len(TEMPLATES))
SMS_REQUEST = Obj(required={
    "method": Str(enum=("POST",)), "path": Str(r"^/v1/Accounts/[^/]+/Sms/send\.json$"),
    "auth": Str(enum=("basic",)),
    "form": Obj(required={"From": Str(), "To": Str(E164_IN_RE), "Body": Str(), "DltEntityId": Str(r"^\d+$"),
                          "DltTemplateId": Str(r"^\d+$"), "StatusCallback": Str(r"^https?://\S+\?t=v1\.")})})
EMAIL_HEADERS = Obj(required={"From": Str(r"^Nivas <[^>]+>$"), "Message-ID": Str(r"^<[0-9a-f-]+@[^>]+>$"),
                              "Content-Type": Str(r"^multipart/alternative")},
                    optional={"Reply-To": Str(), "List-Unsubscribe": Str(r"^<https?://[^>]+>(, <mailto:[^>]+>)?$"),
                              "List-Unsubscribe-Post": Str(r"^List-Unsubscribe=One-Click$")})

SHAPES = {"OtpSendRequest": OTP_REQ, "TemplateCatalogue": TEMPLATE_CATALOGUE, "SmsProviderRequest": SMS_REQUEST,
          "EmailHeaders": EMAIL_HEADERS}

EXAMPLES = {
    "templates": [{"id": i, "producer": p, "channels": c, "category": k} for i, p, c, k in TEMPLATES],
    "templateAliases": TEMPLATE_ALIASES,
    "smsProviderRequest": {
        "method": "POST", "path": "/v1/Accounts/qa1-dev-sid/Sms/send.json", "auth": "basic",
        "form": {"From": "NIVASI", "To": "+919000000004", "Body": "123456 is your Nivas sign-in code. It expires in 10 minutes.",
                 "DltEntityId": "1101000000000000001", "DltTemplateId": "1107000000000000001",
                 "StatusCallback": "http://localhost:8080/api/v1/notifications/sms/status?t=v1.eyJ1Ijoic21zY2IifQ.c2ln"},
        "note": "Exotel-shaped; base URL NIVAS_SMS_BASE_URL (the QA1-I stub on :9119 locally). Fake number and ids."},
    "alertEmailHeaders": {
        "From": "Nivas <alerts@nivas.example>", "Message-ID": "<de11e000-0000-4000-8000-000000000001@nivas.example>",
        "Content-Type": "multipart/alternative; boundary=qa1",
        "List-Unsubscribe": "<http://localhost:3000/alerts/unsubscribe/one-click?t=v1.x.y>, <mailto:unsubscribe@nivas.example>",
        "List-Unsubscribe-Post": "List-Unsubscribe=One-Click"},
    "transactionalEmailHeaders": {
        "From": "Nivas <hello@nivas.example>", "Message-ID": "<de11e000-0000-4000-8000-000000000002@nivas.example>",
        "Content-Type": "multipart/alternative; boundary=qa1"},
}


def _fixtures():
    F = {}
    req = {"purpose": "SIGN_IN", "channel": "SMS", "address": "+919000000004", "code": "123456",
           "dedupeKey": "otp-6f1d2c3b"}
    F["internal.otp"] = fx("NoBody", 202, None, method="POST", path="/internal/notifications/otp", auth="service",
                           req=req)
    F["internal.otp"]["requestShape"] = "OtpSendRequest"
    F["internal.otp.sms_unavailable"] = err("sms_unavailable", 503, "SMS is not available", method="POST",
                                            path="/internal/notifications/otp", auth="service",
                                            notes="otp-service stores the code and counts limits only on 202")
    F["internal.otp.destination_limited"] = err("destination_limited", 429, "Too many codes to this number",
                                                method="POST", path="/internal/notifications/otp", auth="service")
    return F


FIXTURES = _fixtures()


def c_internal_otp(ctx, a):
    r = ctx.request("POST", "/internal/notifications/otp",
                    body={"purpose": "SIGN_IN", "channel": "SMS", "address": "+910000000000", "code": "000000",
                          "dedupeKey": "qa1-contract"})
    a.status(r, 404)


CHECKS = [LiveCheck("3.17.internal-otp-not-at-edge", "POST /internal/notifications/otp is 404 at the gateway",
                    c_internal_otp)]
for _c in CHECKS:
    _c.section = SECTION
