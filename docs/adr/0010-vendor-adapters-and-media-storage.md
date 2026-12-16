# 10. Vendor adapters behind ports, off by default; photos through object storage

**Status:** accepted (round 2; tech-design §A5, DEC-04, DEC-13)

## Context

Round 1 ran without a single vendor: email and SMS were logged, payments went
through a mock gateway, and photos were links pasted from an allowlisted host.
Launch needs real email (SMTP), real SMS (an Indian provider under DLT rules),
real payments (Razorpay) and photo upload. It also needs every developer, CI
run and UAT stack to keep working without any vendor account, and it must be
impossible to ship production with a stand-in still switched on.

Photos add a security problem of their own: user-supplied images are a classic
way to serve malware, leak location (EXIF GPS) or exhaust memory (decompression
bombs).

## Decision

### One port per vendor, one property selects the adapter

| Capability | Port | Adapters | Selected by | Default |
| --- | --- | --- | --- | --- |
| Email (notification) | `NotificationProvider` (channel EMAIL) | `SmtpEmailProvider`; logging | `NIVAS_EMAIL_PROVIDER` | `logging` |
| SMS (notification, used by otp) | `SmsGateway` behind `DltSmsProvider` | `ExotelSmsGateway`; `LoggingSmsGateway` | `NIVAS_SMS_PROVIDER` | `logging` |
| Payments (monetization) | `PaymentGateway` | `RazorpayPaymentGateway`; `MockPaymentGateway` | `nivas.payments.gateway` (`NIVAS_PAYMENT_GATEWAY`) | `mock` |
| Photo storage (listing) | `MediaStorage` | `S3MediaStorage` (any S3-compatible store) | `NIVAS_MEDIA_UPLOADS_ENABLED` | off: pasted links only |
| Server-side analytics (monetization, listing) | GA4 Measurement Protocol senders | — | `NIVAS_GA_MP_ENABLED` | off |
| WhatsApp (notification and otp; F-41, pulled-in P2) | `NotificationProvider` (channel WHATSAPP) | `WhatsAppCloudProvider` (Meta WhatsApp Cloud API, approved templates only); none when off | `NIVAS_WHATSAPP_ENABLED` **and** `NIVAS_WHATSAPP_PHONE_NUMBER_ID` and `NIVAS_WHATSAPP_TOKEN` (flag on but incomplete: off, warned at start-up; DEC-101) | off |

The logging or mock implementation is `matchIfMissing`, so a service with no
configuration starts with nothing external switched on. Vendor field names live
only inside their adapter. Every adapter has explicit connect and read timeouts,
and its integration test runs against a local stub server, never the vendor.

Locally, `infra/docker-compose.yml` adds Mailpit (SMTP) and MinIO (S3) so the
real SMTP and S3 adapters run end to end on a laptop (DEC-13); the mock payment
gateway signs its webhooks with real HMAC, so the verification path is the one
production uses.

### The business action never waits for a vendor, except OTP

Email and transactional SMS go through the notification outbox and delivery log:
an enquiry or a payment commits first, and delivery is retried with backoff
(six attempts for email, then DEAD with a metric). OTP is the exception: the code
is stored and the rate limit is counted only after the provider accepted the
SMS (`POST /internal/notifications/otp` → 202), so a failed send neither locks a
user out nor pretends to succeed (503 `sms_unavailable`). In production the
logging SMS provider counts as disabled.

SMS cost and abuse are capped in notification-service (per destination per
hour and per day, and a platform cap `NIVAS_SMS_DAILY_CAP`). A template with no
registered DLT id is never sent.

WhatsApp (DEC-101) is built and off by default. It sends only Meta-approved
templates (`NIVAS_WHATSAPP_TEMPLATES`), only to people who opted in (a WhatsApp
code needs no stored opt-in: the person picked the channel), with its own caps
(`NIVAS_WHATSAPP_DAILY_CAP`, 2000). Its delivery-status webhook
`POST /api/v1/notifications/whatsapp/webhook` is verified with
`NIVAS_WHATSAPP_APP_SECRET` (missing secret or bad signature: 401, nothing
updated); Meta's subscription check needs `NIVAS_WHATSAPP_VERIFY_TOKEN`.

### Payments: the webhook is the only source of truth

As in [ADR 0007](0007-payments-and-webhooks.md): the browser opens Razorpay's
checkout (card data never reaches Nivas), and only a verified webhook or a
server-side reconciliation (`fetchOrderPayments`) marks an order paid. The order
lifecycle, refunds and the order-closure rules of DEC-92 are summarised in
[architecture.md](../architecture.md#payments-lifecycle).

### Photos: presigned upload, server-side re-encode, originals never public

1. `POST /api/v1/media/uploads` checks type, size and the user's quota, records a
   PENDING upload and presigns a PUT for that exact key, content type and length
   (5 minutes).
2. The browser uploads straight to the **private** uploads bucket.
3. `POST /api/v1/media/uploads/{id}/complete` checks the object exists with the
   declared size, and queues it.
4. `MediaWorker` (claims rows with `FOR UPDATE SKIP LOCKED`, safe across
   instances) reads at most 10 MB, sniffs the magic bytes (JPEG, PNG, WebP; the
   declared type is ignored), rejects images under 800×600, over 40 MP or wider
   than 4:1 from the header alone, decodes with subsampling, applies the EXIF
   orientation, and writes JPEG derivatives (320, 640, 1024, 1600 px wide and a
   1200×630 cover) to the **public** bucket. The re-encode writes no metadata,
   so EXIF and GPS are gone, and only bytes we produced are ever served. The
   original is deleted.
5. A listing attaches `{mediaId}` (READY, owned by the caller, unattached) or a
   pasted https link from `NIVAS_IMAGE_URL_HOSTS`.
6. Unattached uploads are deleted after `NIVAS_MEDIA_ORPHAN_TTL` (24 h); the
   uploads bucket also has a 7-day lifecycle rule as a backstop.

Presigned URLs and credentials are never logged, only object keys. No SVG.

### Production refuses stand-ins and development secrets

`ProductionConfigGuard` (nivas-commons) refuses to start with
`NIVAS_ENV=production` when the payment gateway is the mock or a `rzp_test_` key,
paid plans are on without GST details, SMTP is selected without TLS, uploads are
on with a non-https media URL, notification has no postal address, or any value
still carries a development default. Paid plans on the mock gateway are refused
everywhere except `local`, `test` and `ci`. Messages name the variable, never the
value.

### Readiness says what is on, and nothing else

`/actuator/health/readiness` shows `email|sms|whatsapp|payments|media:
enabled|disabled` for the services that have them (`email`, `sms` and
`whatsapp` in notification, `payments` in monetization, `media` in listing),
never a host, bucket or key. An operator can see at a
glance which adapters a deployment runs.

## What it costs

- **Two code paths per vendor.** The logging or mock adapter must keep
  behaving like the real one where it matters (the mock signs webhooks; the
  logging SMS provider refuses OTP in production). Stub-server ITs are the
  only automated proof of the real adapter; the vendor sandbox check is a
  launch-day step.
- **Image processing runs in listing-service.** CPU and memory for decoding sit
  next to the catalogue. Bounded by the 10 MB read, the 40 MP header check,
  subsampled decoding and two worker threads; a separate media service would
  be the next step if upload volume grows.
- **Pasted links stay.** Kept for the demo data and agents who host their own
  images; they are limited to an allowlist of hosts and never re-encoded.
- **OTP depends on the SMS vendor being up.** With SMS off, phone OTP (and so
  phone reveal) is unavailable for everyone, by design rather than by accident.

## Rejected

- **Vendor SDKs called directly from business code.** Quick, and it ties every
  test to a vendor account and every vendor change to business code.
- **Uploading through the API.** Every byte of every photo through
  listing-service and the gateway, and their memory and timeouts sized for it.
- **Serving originals.** Fastest to build; it publishes the uploader's GPS
  position and whatever else the file carries.
- **Feature flags in the web build for uploads.** `GET /api/v1/media/config`
  tells the form whether to show the uploader, so switching storage on needs no
  web rebuild.
- **Silently "sending" SMS when no provider is configured.** It makes OTP look
  like it works in production when nobody can receive a code.
