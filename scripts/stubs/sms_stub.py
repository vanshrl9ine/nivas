#!/usr/bin/env python3
"""Indian SMS provider stub, Exotel-shaped (QA1-I; contract: backlog §3.17.2, tech-design §A5.2). Port 9119.

    python3 scripts/stubs/sms_stub.py [--port 9119] [--mode ok] [--templates 1107…,1107…]

Point notification-service at it with NIVAS_SMS_PROVIDER=exotel and NIVAS_SMS_BASE_URL=http://127.0.0.1:9119.

Vendor API:
    POST /v1/Accounts/{sid}/Sms/send.json   HTTP Basic api_key:api_token, form fields
         From, To, Body, DltEntityId, DltTemplateId, StatusCallback
      -> 200 {"SMSMessage": {"Sid", "AccountSid", "From", "To", "Body", "Status": "queued", "DltTemplateId", …}}
      -> 400 {"RestException": {"Status": 400, "Code", "Message"}} for a missing field, a number that is not an
         Indian mobile, or an unregistered DLT template; 401 without Basic auth (or with the wrong pair when
         NIVAS_SMS_API_KEY / NIVAS_SMS_API_TOKEN are set for the stub).

Modes (POST /__mode {"mode": …}):
    ok                 accept and record
    5xx                503 RestException (the adapter retries once, then OTP is 503 sms_unavailable)
    slow               answer after delaySeconds (default 8 s, beyond the 6 s OTP timeout)
    unknown_template   every send is refused as an unregistered DLT template (400)

Test controls:
    GET  /__requests[?to=+91…]          received messages: sid, to, from, body, dltEntityId, dltTemplateId,
                                        statusCallback, authUser (never the token)
    POST /__callback {"sid", "status": "sent"|"failed"|"failed-dnd", "url"?}
                                        POST the delivery receipt (form, as Exotel does) to the message's
                                        StatusCallback (or url) and return the receiver's status

Numbers are masked in the log (last 4 digits kept); use the fake range +91 90000 0xxxx in tests.
"""

from __future__ import annotations

import argparse
import os
import re
import secrets
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parent))

import _stubcore as core  # noqa: E402

NAME = "sms"
PORT = 9119
MODES = ("ok", "5xx", "slow", "unknown_template")
SEND_PATH = re.compile(r"^/v1/Accounts/([^/]+)/Sms/send\.json$")
INDIAN_MOBILE = re.compile(r"^(?:\+91|91|0)?([6-9]\d{9})$")
REQUIRED = ("From", "To", "Body", "DltEntityId", "DltTemplateId")


def rest_exception(status: int, code: int, message: str) -> dict:
    return {"RestException": {"Status": status, "Code": code, "Message": message}}


class SmsHandler(core.StubHandler):
    def route(self, p: str, raw: bytes):
        st = self.state
        m = SEND_PATH.match(p)
        if not m or self.command != "POST":
            return self.send(404, rest_exception(404, 20404, "The requested resource was not found"))
        cred = self.basic_auth()
        want = (os.environ.get("NIVAS_SMS_API_KEY"), os.environ.get("NIVAS_SMS_API_TOKEN"))
        if cred is None or not cred[0] or not cred[1] or (all(want) and cred != want):
            st.log(f"POST {p} -> 401 (basic auth missing or wrong)")
            return self.send(401, rest_exception(401, 20003, "Authentication failed"))
        form = {k: v[-1] for k, v in urllib.parse.parse_qs(raw.decode("utf-8", "replace"),
                                                             keep_blank_values=True).items()}
        sid = "sm" + secrets.token_hex(15)
        entry = {"sid": sid, "accountSid": m.group(1), "authUser": cred[0], "from": form.get("From"),
                 "to": form.get("To"), "body": form.get("Body"), "dltEntityId": form.get("DltEntityId"),
                 "dltTemplateId": form.get("DltTemplateId"), "statusCallback": form.get("StatusCallback"),
                 "mode": st.mode}
        self.apply_delay()
        missing = [k for k in REQUIRED if not form.get(k)]
        to = INDIAN_MOBILE.match((form.get("To") or "").replace(" ", "").replace("-", ""))
        registered = st.options.get("templates")
        if st.mode == "5xx":
            entry["result"] = 503
        elif missing:
            entry["result"] = 400
            entry["error"] = f"missing {', '.join(missing)}"
        elif not to:
            entry["result"] = 400
            entry["error"] = "not an Indian mobile number"
        elif st.mode == "unknown_template" or (registered and form["DltTemplateId"] not in registered):
            entry["result"] = 400
            entry["error"] = "unregistered DLT template"
        else:
            entry["result"] = 200
        st.record(entry)
        st.log(f"send sid={sid} to={form.get('To')} template={form.get('DltTemplateId')} "
               f"entity={form.get('DltEntityId')} bodyChars={len(form.get('Body') or '')} -> {entry['result']}"
               f"{(' (' + entry['error'] + ')') if entry.get('error') else ''}")
        if entry["result"] == 503:
            return self.send(503, rest_exception(503, 20500, "Service temporarily unavailable"))
        if entry["result"] == 400:
            code = {"unregistered DLT template": 21614, "not an Indian mobile number": 21211}.get(
                entry.get("error"), 21600)
            return self.send(400, rest_exception(400, code, entry["error"]))
        now = core.now_iso()
        return self.send(200, {"SMSMessage": {
            "Sid": sid, "AccountSid": m.group(1), "From": form["From"], "To": "0" + to.group(1),
            "DateCreated": now, "DateUpdated": now, "DateSent": None, "Body": form["Body"],
            "Direction": "outbound-api", "Uri": f"/v1/Accounts/{m.group(1)}/SMS/Messages/{sid}.json",
            "ApiVersion": None, "Price": None, "Status": "queued", "DetailedStatusCode": 21010,
            "DetailedStatus": "PENDING_TO_OPERATOR", "SmsUnits": None,
            "DltEntityId": form["DltEntityId"], "DltTemplateId": form["DltTemplateId"]}})

    def extra_control(self, p: str, raw: bytes):
        st = self.state
        if p == "/__callback" and self.command == "POST":
            body = self.json_body(raw)
            if not isinstance(body, dict) or not body.get("sid"):
                return self.send(400, {"error": "body needs sid"})
            with st.lock:
                msg = next((r for r in st.requests if r["sid"] == body["sid"]), None)
            if msg is None:
                return self.send(404, {"error": "no such message"})
            url = body.get("url") or msg.get("statusCallback")
            if not url:
                return self.send(400, {"error": "the message had no StatusCallback; pass url"})
            status = body.get("status", "sent")
            form = urllib.parse.urlencode({
                "SmsSid": msg["sid"], "To": msg.get("to") or "", "Status": status,
                "DetailedStatus": {"sent": "DELIVERED_TO_HANDSET", "failed": "FAILED",
                                   "failed-dnd": "FAILED_DND"}.get(status, "UNKNOWN"),
                "DetailedStatusCode": {"sent": 20005, "failed": 30001, "failed-dnd": 30004}.get(status, 0),
                "DateSent": core.now_iso(), "SmsUnits": 1}).encode()
            req = urllib.request.Request(url, data=form, method="POST",
                                         headers={"Content-Type": "application/x-www-form-urlencoded"})
            try:
                with urllib.request.urlopen(req, timeout=10) as r:
                    code = r.status
            except urllib.error.HTTPError as e:
                code = e.code
            except (urllib.error.URLError, OSError) as e:
                return self.send(502, {"error": f"callback failed: {e}"})
            st.log(f"callback sid={msg['sid']} status={status} -> {code}")
            return self.send(200, {"sid": msg["sid"], "callbackStatus": code})
        return super().extra_control(p, raw)

    def control(self, p: str, raw: bytes):
        if p == "/__requests" and self.command == "GET" and self.query.get("to"):
            want = re.sub(r"\D", "", self.query["to"])[-10:]
            with self.state.lock:
                rows = [r for r in self.state.requests if re.sub(r"\D", "", r.get("to") or "")[-10:] == want]
            return self.send(200, rows)
        return super().control(p, raw)


def state(templates: list[str] | None = None) -> core.StubState:
    return core.StubState(NAME, MODES, {"delaySeconds": 8, "templates": templates or []})


def serve(host: str = "127.0.0.1", port: int = PORT, log_directory: str | None = None,
          templates: list[str] | None = None):
    st = state(templates)
    return core.make_server(SmsHandler, st, host, port, log_directory), st


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    core.common_args(ap, PORT)
    ap.add_argument("--templates", default=os.environ.get("NIVAS_SMS_STUB_TEMPLATES", ""),
                    help="comma list of registered DLT template ids (empty: any id is accepted)")
    args = ap.parse_args(argv)
    templates = [t.strip() for t in args.templates.split(",") if t.strip()]
    srv, st = serve(args.host, args.port, args.log_dir, templates)
    return core.run_forever(srv, st, args.mode)


if __name__ == "__main__":
    sys.exit(main())
