# Vendor stub servers (QA1-I)

Python 3 standard library only, no installs. Each stub answers the API its adapter calls, records what it
received, switches behaviour at runtime, and logs one line per request with numbers masked and no secret.
CI and the backend ITs never call a vendor: the ITs use WireMock with the same shapes (BE2-19, BE3-07,
BE2-26), and these stubs serve the running stacks (UAT, QA1-K).

| Stub | Command | Port | Adapter settings |
|---|---|---|---|
| Razorpay (orders, payments, refunds, signed webhooks) | `python3 scripts/stubs/razorpay_stub.py` | 9109 | `nivas.payments.gateway=razorpay`, `NIVAS_RAZORPAY_BASE_URL=http://127.0.0.1:9109`, key id/secret/webhook secret as below |
| SMS, Exotel-shaped with DLT ids | `python3 scripts/stubs/sms_stub.py` | 9119 | `NIVAS_SMS_PROVIDER=exotel`, `NIVAS_SMS_BASE_URL=http://127.0.0.1:9119`, any `NIVAS_SMS_ACCOUNT_SID`/`_API_KEY`/`_API_TOKEN` |
| GA4 Measurement Protocol (records events) | `python3 scripts/stubs/ga_mp_stub.py` | 9129 | `NIVAS_GA_MP_ENABLED=true`, `NIVAS_GA_MP_BASE_URL=http://127.0.0.1:9129` |
| all three in one process | `python3 scripts/stubs/all_stubs.py` | all | |

Mailpit (email) is part of the local compose stack (BE1-13), not a stub here.

`--port 0` picks a free port (printed on start), `--mode` sets the starting mode, `--log-dir` the log folder
(default `$NIVAS_STUB_LOG_DIR`, else `$NIVAS_RUN_DIR/stubs`, else `<tmp>/nivas-run/stubs`; on the team stack
`export NIVAS_RUN_DIR=<scratchpad>/run`). Logs are `<log dir>/{razorpay,sms,ga-mp}.log`.

## Where the stubs listen, and services in compose

The stubs bind `127.0.0.1` by default, so the adapter settings above work for services started on the host
(`./mvnw spring-boot:run`, the IDE). Inside a compose container `127.0.0.1` is the container itself, so a
service running in compose cannot reach a loopback stub. For that case:

1. Start the stubs on an address the containers can reach: `python3 scripts/stubs/all_stubs.py --host 0.0.0.0`
   (or `export NIVAS_STUB_HOST=0.0.0.0`; every stub reads it as its default). The stub prints a warning when it
   is not on loopback.
2. Firewall ports 9109, 9119 and 9129 to the local machine and the Docker bridge, for example
   `sudo ufw deny in on <public interface> to any port 9109:9129 proto tcp`, or bind the Docker bridge address
   (`--host 172.17.0.1`) instead of `0.0.0.0`.
3. Point the services at the host through `host.docker.internal`, and on Linux add the host-gateway mapping to
   each service that calls a stub (a local override file, never the shared stack's compose file):

   ```yaml
   services:
     monetization-service:
       extra_hosts: ["host.docker.internal:host-gateway"]
       environment:
         NIVAS_RAZORPAY_BASE_URL: http://host.docker.internal:9109
         NIVAS_GA_MP_BASE_URL: http://host.docker.internal:9129
     notification-service:
       extra_hosts: ["host.docker.internal:host-gateway"]
       environment:
         NIVAS_SMS_BASE_URL: http://host.docker.internal:9119
   ```

**Never expose the stubs beyond the local machine.** They have no authentication: `/__requests` on the SMS stub
returns message bodies with sign-in and verification codes, `/__callback` POSTs to any URL it is given, and
`/__mode` changes behaviour for every caller. Do not bind a public address, publish the ports, or run them on a
shared host other people can reach.

## Control endpoints (every stub)

| Request | Effect |
|---|---|
| `GET /__health` | `{"stub", "mode"}` |
| `GET /__mode`, `POST /__mode {"mode": "...", "delaySeconds": 8}` | read or switch mode at runtime (unknown mode: 400) |
| `GET /__requests` | everything received (secrets never stored) |
| `POST /__reset` | forget all state, mode back to `ok` |

Modes: Razorpay `ok | 5xx | slow`; SMS `ok | 5xx | slow | unknown_template` (`slow` defaults to 8 s, beyond the
6 s OTP timeout; `{"templates": [...]}` restricts the accepted DLT template ids); GA `ok | 5xx | slow`.

## Razorpay

Vendor API with HTTP Basic `key_id:key_secret`: `POST /v1/orders` (amount in paise, `INR`, `receipt` ≤ 40 chars),
`GET /v1/orders/{id}`, `GET /v1/orders/{id}/payments` (reconciliation), `GET /v1/payments/{id}`,
`POST /v1/payments/{id}/refund` (`notes.reference`), `GET /v1/payments/{id}/refunds` (idempotent refunds).
Errors use Razorpay's `{"error": {"code": "BAD_REQUEST_ERROR", "description", "field"?, ...}}`.

Paying an order (test control, no auth):

```sh
curl -s localhost:9109/__pay -d '{"orderId":"order_…","status":"captured",
      "webhook":{"url":"http://localhost:8080/api/v1/payments/webhook","replay":false}}'
```

returns the payment, the Standard Checkout result `{razorpay_order_id, razorpay_payment_id, razorpay_signature}`
for `POST /api/v1/orders/{id}/confirm`, and the webhook delivery statuses. Webhook options: `event`
(`payment.captured | payment.failed | order.paid | payment.authorized`), `badSignature` (signed with the wrong
secret, expect 401), `replay` (identical body and `X-Razorpay-Event-Id` twice, expect one fulfilment),
`amountMismatch` (captured amount 100 paise short, expect no fulfilment). `POST /__webhook {"orderId"|"paymentId",
"url", ...}` re-sends for an existing payment. `status: "failed"` with `errorReason` makes a failed payment.

Without the server: `python3 scripts/stubs/razorpay_stub.py webhook --url … --order order_… --amount-paise 49900
[--event …] [--bad-signature] [--replay] [--amount-mismatch]`.

Signatures are Razorpay's: `X-Razorpay-Signature` = hex HMAC-SHA256(webhook secret, raw body); checkout
signature = hex HMAC-SHA256(key secret, `order_id|payment_id`). Secrets come from `NIVAS_RAZORPAY_KEY_ID`,
`NIVAS_RAZORPAY_KEY_SECRET`, `NIVAS_RAZORPAY_WEBHOOK_SECRET`, else the dev defaults `rzp_test_devonlystub01`,
`dev-only-razorpay-key-secret-change-me`, `dev-only-razorpay-webhook-secret-change-me` (DEC-29; the production
guard refuses all of them). The contract fixtures in `scripts/contract` use the same secrets.

## SMS (Exotel-shaped)

`POST /v1/Accounts/{sid}/Sms/send.json`, Basic auth, form `From, To, Body, DltEntityId, DltTemplateId,
StatusCallback` → `200 {"SMSMessage": {"Sid", "Status": "queued", ...}}`. 400 `RestException` for a missing
field, a non-Indian number or an unregistered template; 401 without auth (or the wrong pair when the stub's own
env has `NIVAS_SMS_API_KEY`/`_API_TOKEN`). `GET /__requests?to=+91…` returns what a number received (OTP tests
read the code here). `POST /__callback {"sid", "status": "sent|failed|failed-dnd"}` posts Exotel's delivery
receipt form to the message's `StatusCallback`. Use fake numbers (`+91 90000 0xxxx`); the log keeps only the
last 4 digits.

## GA Measurement Protocol

`POST /mp/collect?measurement_id=&api_secret=` → 204; `POST /debug/mp/collect` → 200 `{"validationMessages"}`
(client id, 1–25 events, names, reserved prefixes, `purchase` needs `transaction_id`, `value`, `currency`,
`items`). `GET /__events?name=purchase` lists the recorded events (the API secret is never stored).

## Self-tests

```sh
python3 -m unittest discover -s scripts/stubs/tests     # about 5 s, free ports only
```
