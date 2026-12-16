"""§3.7 Identity (identity-service, be3) and §3.8 gateway behaviour (be1, BE1-07)."""

from __future__ import annotations

from ..runner import LiveCheck, NotRun
from ..schema import E164_IN_RE, Bool, Const, Int, Nullable, Obj, Str
from .common import DATETIME, NO_STORE, UUID, err, fx
from .data import USER_IDS

SECTION = "3.7"
TITLE = "Identity and gateway"
FILE = "3.7-identity-gateway.json"

ME = Obj(required={
    "id": UUID, "email": Nullable(Str()), "fullName": Nullable(Str()), "phone": Nullable(Str(E164_IN_RE)),
    "role": Str(enum=("SEEKER", "OWNER", "AGENT", "ADMIN")), "emailVerified": Bool(), "phoneVerified": Bool(),
    "createdAt": DATETIME,
    "hasPassword": Bool(), "sellerType": Nullable(Str(enum=("OWNER", "AGENT"))),
    "agencyName": Nullable(Str()), "agentReraNumber": Nullable(Str()), "agentReraState": Nullable(Str()),
})
EMPTY = Obj(closed=True)
SELLER_TYPE_CHANGE = Obj(required={"id": UUID, "sellerType": Str(enum=("OWNER", "AGENT"))})

LOGIN = Obj(required={"accessToken": Str(), "refreshToken": Str(), "tokenType": Const("Bearer"),
                      "expiresInSeconds": Int(min=1), "user": ME.extend(optional={})})

SHAPES = {"Me": ME, "Empty": EMPTY, "AdminSellerType": SELLER_TYPE_CHANGE, "Login": LOGIN}


def _me(**over):
    d = {"id": USER_IDS["seeker"], "email": "seeker@nivas.test", "fullName": "Test Seeker", "phone": "+919000000003",
         "role": "SEEKER", "emailVerified": True, "phoneVerified": False, "createdAt": "2026-12-01T10:00:00Z",
         "hasPassword": True, "sellerType": None, "agencyName": None, "agentReraNumber": None, "agentReraState": None}
    d.update(over)
    return d


def _fixtures():
    F = {}
    A = "/api/v1/auth"
    F["auth.login"] = fx("Login", 200, {"accessToken": "qa1-fixture-access-token", "refreshToken": "qa1-fixture-refresh",
                                         "tokenType": "Bearer", "expiresInSeconds": 900,
                                         "user": _me(phoneVerified=True)},
                         method="POST", path=f"{A}/login", req={"email": "seeker@nivas.test", "password": "…"},
                         private=True, notes="the mock accepts any credentials; tokens are opaque strings; its accounts have "
                                               "verified phones, so a reveal answers 200")
    F["auth.me"] = fx("Me", 200, _me(), path=f"{A}/me", auth="U", headers=NO_STORE, private=True)
    F["auth.me.agent"] = fx("Me", 200, _me(id=USER_IDS["agent"], role="AGENT", email="agent@nivas.test",
                                           fullName="Test Agent", sellerType="AGENT", phoneVerified=True,
                                           agencyName="Southside Homes",
                                           agentReraNumber="PRM/KA/RERA/1251/309/AG/180223/001234",
                                           agentReraState="Karnataka"),
                            path=f"{A}/me", auth="U", headers=NO_STORE, private=True, state="AGENT")
    F["auth.me.phone-only"] = fx("Me", 200, _me(email=None, hasPassword=False, emailVerified=False, phoneVerified=True),
                                 path=f"{A}/me", auth="U", headers=NO_STORE, private=True, state="PHONE_ONLY")
    F["auth.password.forgot"] = fx("Empty", 202, {}, method="POST", path=f"{A}/password/forgot",
                                   req={"email": "nobody@nivas.test"}, notes="202 {} always")
    F["auth.password.reset"] = fx("NoBody", 204, None, method="POST", path=f"{A}/password/reset",
                                  req={"token": "…", "newPassword": "a-long-new-passphrase"})
    F["auth.password.reset.invalid_token"] = err("invalid_token", 400, "This link has expired", method="POST",
                                                 path=f"{A}/password/reset",
                                                 req={"token": "qa1-not-a-token", "newPassword": "qa1-Long-pass-1234"})
    F["auth.password.reset.validation_failed"] = err(
        "validation_failed", 400, "Some fields need attention", method="POST", path=f"{A}/password/reset",
        errors=[{"field": "newPassword", "code": "too_short", "message": "Use at least 12 characters"}])
    F["auth.phone.request"] = fx("NoBody", 202, None, method="POST", path=f"{A}/me/phone/request", auth="U",
                                 req={"phone": "+919000000003"})
    # Review B3-W1-3: the request step never says whether another account holds the number (202, no code sent);
    # phone_in_use is answered only at verify, once the caller has proved they hold the handset.
    for code, status in [("rate_limited", 429), ("sms_unavailable", 503)]:
        F[f"auth.phone.request.{code}"] = err(code, status, code.replace("_", " "), method="POST",
                                              path=f"{A}/me/phone/request", auth="U")
    F["auth.phone.verify.phone_in_use"] = err("phone_in_use", 409, "This number is on another account",
                                              method="POST", path=f"{A}/me/phone/verify", auth="U")
    F["auth.phone.verify"] = fx("Me", 200, _me(phoneVerified=True), method="POST", path=f"{A}/me/phone/verify",
                                auth="U", req={"phone": "+919000000003", "code": "123456"}, private=True)
    F["auth.phone.verify.invalid_code"] = err("invalid_code", 400, "That code is not right", method="POST",
                                              path=f"{A}/me/phone/verify", auth="U")
    F["auth.login.rate_limited"] = err("rate_limited", 429, "Too many attempts", method="POST", path=f"{A}/login",
                                       headers={"Retry-After": "900"})
    F["auth.login.invalid_credentials"] = err("invalid_credentials", 401, "Invalid email or password", method="POST",
                                          path=f"{A}/login", notes="identical for unknown email and wrong password")
    F["auth.profile"] = fx("Me", 200, _me(fullName="Test Seeker Two"), method="PATCH", path=f"{A}/me/profile",
                           auth="U", req={"fullName": "Test Seeker Two"}, private=True)
    F["auth.profile.invalid_rera_number"] = err("invalid_rera_number", 400, "Check the RERA number", method="PATCH",
                                                path=f"{A}/me/profile", auth="U")
    F["auth.email.change"] = fx("NoBody", 202, None, method="POST", path=f"{A}/me/email", auth="U",
                                req={"email": "new@nivas.test"})
    F["auth.email.change.email_in_use"] = err("email_in_use", 409, "That email is in use", method="POST",
                                              path=f"{A}/me/email", auth="U")
    F["auth.email.verify"] = fx("Empty", 200, {}, method="POST", path=f"{A}/email/verify", req={"token": "…"})
    F["auth.email.verify.invalid_token"] = err("invalid_token", 400, "This link has expired", method="POST",
                                               path=f"{A}/email/verify")
    F["auth.password.change"] = fx("NoBody", 204, None, method="POST", path=f"{A}/me/password", auth="U")
    F["auth.password.change.weak_password"] = err("weak_password", 400, "Choose a longer password", method="POST",
                                                  path=f"{A}/me/password", auth="U")
    F["auth.password.change.reauth_required"] = err("reauth_required", 403, "Confirm it's you first",
                                                    method="POST", path=f"{A}/me/password", auth="U")
    F["auth.delete"] = fx("NoBody", 204, None, method="DELETE", path=f"{A}/me", auth="U", req={"confirm": "DELETE"})
    F["auth.delete.reauth_required"] = err("reauth_required", 403, "Confirm it's you first", method="DELETE",
                                           path=f"{A}/me", auth="U")
    F["admin.users.deactivate"] = fx("NoBody", 204, None, method="POST",
                                     path=f"/api/v1/admin/users/{USER_IDS['owner2']}/deactivate", auth="A")
    F["admin.users.deactivate.forbidden"] = err("forbidden", 403, "Admins only", method="POST",
                                                path=f"/api/v1/admin/users/{USER_IDS['owner2']}/deactivate", auth="U")
    F["admin.users.seller-type"] = fx("AdminSellerType", 200, {"id": USER_IDS["owner2"], "sellerType": "AGENT"},
                                      method="POST", path=f"/api/v1/admin/users/{USER_IDS['owner2']}/seller-type",
                                      auth="A", req={"sellerType": "AGENT", "reason": "Lists for several owners"})
    F["auth.otp.request.channel_unavailable"] = err("channel_unavailable", 400, "WhatsApp codes are off",
                                                    method="POST", path=f"{A}/otp/request",
                                                    req={"phone": "+919000000003", "channel": "WHATSAPP"})
    F["auth.otp.request.sms_unavailable"] = err("sms_unavailable", 503, "We can't send codes right now",
                                                method="POST", path=f"{A}/otp/request")
    # §3.8 gateway
    F["gateway.internal"] = err("not_found", 404, "No such endpoint", path="/internal/places",
                                notes="every /internal/** path is 404 at the gateway")
    F["gateway.prometheus"] = err("not_found", 404, "No such endpoint", path="/actuator/prometheus")
    return F


FIXTURES = _fixtures()


# ---------------------------------------------------------------- live checks
def c_me(ctx, a):
    r = ctx.get("/auth/me", auth="seeker")
    a.status(r, 200)
    a.shape(r, ME)
    a.cache(r, "private, no-store")


def c_phone_request_taken(ctx, a):
    """Review B3-W1-3: asking for a code for a number another account has verified is 202, like any number."""
    owner = ctx.get("/auth/me", auth="owner").json or {}
    phone = owner.get("phone") if owner.get("phoneVerified") else None
    if not phone and ctx.fixture_refs:
        phone = "+919000000003"  # the fixtures' verified number (auth.me.phone-only)
    if not phone:
        raise NotRun("the owner account needs a verified phone")
    seeker = ctx.get("/auth/me", auth="seeker").json or {}
    if seeker.get("id") == owner.get("id") and not ctx.fixture_refs:
        raise NotRun("the owner and seeker accounts must differ")
    r = ctx.request("POST", "/auth/me/phone/request", auth="seeker", body={"phone": phone})
    a.status(r, 202)
    a.that("phone_in_use" not in r.raw, "the request step tells the caller the number is taken")


def c_reset_invalid(ctx, a):
    r = ctx.request("POST", "/auth/password/reset", body={"token": "qa1-not-a-token", "newPassword": "qa1-Long-pass-1234"})
    a.problem(r, 400, "invalid_token")


def c_forgot(ctx, a):
    r = ctx.request("POST", "/auth/password/forgot", body={"email": "qa1-nobody@nivas.test"})
    a.status(r, 202)
    a.shape(r, EMPTY)


def c_admin_forbidden(ctx, a):
    r = ctx.request("POST", "/admin/users/00000000-0000-4000-8000-000000000000/deactivate", auth="seeker")
    a.status(r, 403)


def c_admin_anon(ctx, a):
    r = ctx.request("POST", "/admin/users/00000000-0000-4000-8000-000000000000/seller-type",
                    body={"sellerType": "AGENT", "reason": "qa1 contract check"})
    a.status(r, 401)


def c_prometheus(ctx, a):
    a.status(ctx.get("/actuator/prometheus"), 404)


def c_internal(ctx, a):
    for p in ("/internal/places", "/internal/listings/00000000-0000-4000-8000-000000000000/contact",
              "/internal/placements/live?surface=SEARCH_TOP&scope=bengaluru"):
        r = ctx.get(p)
        a.that(r.status == 404, f"GET {p} at the gateway -> {r.status}, expected 404")
    r = ctx.request("POST", "/internal/notifications/otp", body={})
    a.that(r.status == 404, f"POST /internal/notifications/otp at the gateway -> {r.status}, expected 404")


def c_edge_header_stripped(ctx, a):
    # A client cannot claim to be the trusted edge: the request still behaves as anonymous.
    r = ctx.get("/auth/me", headers={"X-Nivas-Edge-Trusted": "true"})
    a.status(r, 401)


def c_noindex_everywhere(ctx, a):
    seen = [r for r in ctx.client.log if "/api/" in r.url]
    if not seen:
        a.fail("no API responses were recorded")
        return
    missing = [r for r in seen if "noindex" not in (r.headers.get("X-Robots-Tag") or "").lower()]
    a.that(not missing, f"{len(missing)} of {len(seen)} API responses lack X-Robots-Tag: noindex "
                        f"(first: {missing[0].method} {missing[0].url} {missing[0].status})" if missing else "")


CHECKS = [
    LiveCheck("3.7.me-fields", "GET /auth/me adds hasPassword, sellerType, agency fields; private", c_me),
    LiveCheck("3.7.phone-request-taken", "phone code request for another account's number -> 202 (B3-W1-3)",
              c_phone_request_taken, writes=True),
    LiveCheck("3.7.password-reset-invalid", "reset with a bad token -> 400 invalid_token", c_reset_invalid),
    LiveCheck("3.7.password-forgot", "forgot password -> 202 {} (consumes the 5/hour budget)", c_forgot, writes=True),
    LiveCheck("3.7.admin-users-seeker", "admin users endpoint as seeker -> 403", c_admin_forbidden),
    LiveCheck("3.7.admin-users-anonymous", "admin users endpoint anonymous -> 401", c_admin_anon),
    LiveCheck("3.8.prometheus-not-at-edge", "/actuator/prometheus at the gateway -> 404", c_prometheus),
    LiveCheck("3.8.internal-not-at-edge", "/internal/** at the gateway -> 404", c_internal),
    LiveCheck("3.8.edge-trusted-header-ignored", "a client-sent X-Nivas-Edge-Trusted grants nothing", c_edge_header_stripped),
    LiveCheck("3.8.noindex-every-response", "every API response carries X-Robots-Tag: noindex", c_noindex_everywhere,
              run_last=True),
]
for _c in CHECKS:
    _c.section = _c.id[:3]
