# Architecture

Postgres is the system of record. Elasticsearch serves search and is derived
from it — always rebuildable, never authoritative. Redis carries the state that
must be shared across instances but does not belong in a relational store.

## System overview

Nivas is ten services behind one gateway. Each owns its data; they share events,
not tables. The reasoning, the rules and what they cost are in
[ADR 0008](adr/0008-microservices.md).

```mermaid
flowchart TB
    WEB["Next.js 16<br/><i>nivas-web</i>"]
    GW["gateway :8080<br/><small>routing · CORS · edge limit · request id</small>"]
    WEB -->|"REST + Bearer"| GW

    subgraph svc["Services (each validates the token itself)"]
        direction TB
        ID["identity :8081<br/><small>users · tokens · JWKS</small>"]
        OTP["otp :8089"]
        LST["listing :8082<br/><small>lifecycle · quality · views</small>"]
        SRCH["search :8083<br/><small>search · home · trending</small>"]
        LEAD["lead :8084<br/><small>enquiries · CRM</small>"]
        ENG["engagement :8085<br/><small>shortlist · alerts · reviews</small>"]
        MON["monetization :8086<br/><small>billing · placements</small>"]
        ANA["analytics :8087"]
        NOTI["notification :8088"]
    end

    GW --> ID & LST & SRCH & LEAD & ENG & MON & ANA & NOTI
    ID -->|HTTP| OTP

    KFK{{"Kafka<br/>listing · listing-views · user · lead · billing · notification"}}
    ES[("Elasticsearch<br/><b>derived index</b>")]
    PG[("Postgres<br/><b>one database per service</b>")]
    RD[("Redis")]

    ID & LST & LEAD & ENG & MON & OTP -->|"outbox → relay"| KFK
    KFK --> SRCH & LEAD & ENG & MON & ANA & NOTI & LST
    SRCH --> ES
    ID & LST & LEAD & ENG & MON & ANA & NOTI --> PG
    GW & ID & OTP & LST & SRCH & LEAD & ENG -.-> RD

    SRCH -.->|"rebuild: page snapshots"| LST
    SRCH -.->|"placements"| MON
    ENG -.->|"POST /internal/search"| SRCH

    classDef store fill:#e8f0fe,stroke:#4285f4,color:#1a1a1a
    classDef derived fill:#fef7e0,stroke:#f9ab00,color:#1a1a1a
    class PG,RD store
    class ES derived
```

Dotted lines are synchronous calls; each has a timeout, a circuit breaker and a
fallback. The index is still derived: `POST /api/v1/admin/index/rebuild` on
search pages every listing out of `listing-service` into a fresh index and swaps
an alias, so it can be thrown away and rebuilt at any time.

## Service map

| Service | Port | Owns (data and behaviour) | Database | Publishes | Consumes |
| --- | --- | --- | --- | --- | --- |
| gateway | 8080 | Routing, CORS, edge rate limits, edge trust, request body cap | — (Redis) | — | — |
| identity | 8081 | Accounts, sign-in, tokens and JWKS, password reset, email verification, admin audit, account deletion | `identity` | `nivas.user.v1`, `nivas.notification.v1` | — |
| listing | 8082 | Listings and their lifecycle, places registry, SEO and sitemap feed, reports and moderation, photo uploads, view counts | `listing` | `nivas.listing.v1`, `nivas.listing-views.v1`, `nivas.notification.v1` | user, billing (entitlements) |
| search | 8083 | Search, home sections, trending, map search, price stats, promoted serving | — (Elasticsearch, derived) | — | listing, listing-views |
| lead | 8084 | Enquiries, contact reveals, seller CRM | `lead` | `nivas.lead.v1`, `nivas.notification.v1` | user, listing |
| engagement | 8085 | Shortlist, saved searches and alerts, price drops, locality reviews | `engagement` | `nivas.notification.v1` | listing, listing-views, user |
| monetization | 8086 | Packages, checkout, orders, payments, invoices and credit notes, entitlements, placement inventory | `monetization` | `nivas.billing.v1`, `nivas.notification.v1` | listing |
| analytics | 8087 | Seller statistics, promotion counting, lead attribution, the weekly digest | `analytics` | `nivas.notification.v1` (digest) | listing, listing-views, lead, promotion |
| notification | 8088 | In-app inbox, email, SMS, preferences, OTP delivery | `notification` | `nivas.promotion.v1` (email impressions) | notification, user |
| otp | 8089 | One-time codes: generate, rate limit, verify | — (Redis) | — | — |

Ports are the `NIVAS_PORT` defaults. Each service owns its database and its
Flyway history; no service reads another's tables.

## Internal calls

`/internal/**` is closed at the gateway (404) and, in every service, needs a
service token (client credentials from identity, `NIVAS_CLIENT_SECRET` and
`NIVAS_TOKEN_URI`) rather than a user token. Every call has a timeout, and the
caller degrades as listed.

| Caller → callee | Call | Used for | When the callee fails |
| --- | --- | --- | --- |
| search → listing | `GET /internal/places` | Cities, localities, aliases for search, type-ahead places and SEO buckets (BE2-02) | Cached copy, stale on error |
| search → listing | `GET /internal/localities` | Locality directory | Cached copy |
| search → listing | `GET /internal/listings/snapshots` | Index rebuild, paged | Rebuild fails; the live alias is untouched |
| search → monetization | `GET /internal/placements/live?surface&scope` | Promoted serving and home pages | 300 ms timeout and circuit breaker; slots empty |
| engagement → search | `POST /internal/search` | Matching homes for saved-search alerts | Alert run retried next cycle |
| engagement → search | `POST /internal/search/promoted` | The alert's sponsored home (ALERT_EMAIL) | Alert goes out without the sponsor |
| engagement → listing | `GET /internal/listings/{id}`, `GET /internal/localities/{slug}` | A save of a listing the replica does not have, or still has as a draft; locality reviews | Falls back to the replica (an unknown id is saved, a draft is 404), or 503 |
| lead → listing | `GET /internal/listings/{id}/contact` | Owner, status, contact preference and address for a reveal (§3.13) | Reveal 503 `temporarily_unavailable` (fails closed) |
| lead → listing | `GET /internal/listings/{id}` | Replica miss on an enquiry | 503 |
| listing → search | `GET /internal/search/price-stats` | F-26 price outlier check | Check skipped |
| listing → identity | `GET /internal/users/{id}/phone-verification` | A reporter whose replica row says "unverified" (W3-QA1-BE1-1, DEC-108 b, DEC-109 a); 500 ms | The replica's answer stands: the report counts as unverified |
| listing → monetization | `GET /internal/entitlements/{userId}` | A publish the replica would refuse because the plan is full: the seller may have just bought one (W3-QA1-BE1-3); 500 ms | The replica's answer stands: 409 `plan_limit_reached` |
| monetization → listing | `GET /internal/listings/{id}` | A boost bought seconds after publishing, before the replica caught up | Checkout 409 or 503 |
| monetization → analytics | `GET /internal/analytics/placements/stats` | The seller's placement report | "Figures temporarily unavailable" |
| identity → otp, lead → otp | `POST /internal/otp/send`, `POST /internal/otp/verify` | Sign-in, phone verification, lead OTP | 503 `sms_unavailable` |
| otp → notification | `POST /internal/notifications/otp` | Synchronous OTP send (§A5.2) | 503 `sms_unavailable`; no code stored |
| identity (internal) | `POST /internal/users/republish` | The same replica backfill, for a caller holding a service token with the internal authority. Not reachable from outside: the gateway answers 404 for `/internal/**`. Operators use `POST /api/v1/admin/users/republish` as an ADMIN instead (launch runbook) | Re-run |
| operator → monetization | `GET /internal/placements/by-listing/{id}` | Placements panel in seller analytics | Panel empty |

Not internal, but server-to-server: the website's `/r/[token]` route calls
`POST /api/v1/analytics/promotion-clicks` with the edge key (edge-only write,
below).

## Events and topics

Every event goes out through the outbox of the service that owns the change
(view beacons excepted: they go straight to Kafka, as a lost view is
acceptable) and is consumed through an inbox table (exactly-once effect). Keys preserve
per-aggregate order; consumers ignore unknown fields (`EventCodec`,
`FAIL_ON_UNKNOWN_PROPERTIES=false`) and older versions. Poison messages go to
`<topic>.DLT`.

| Topic | Key | Events | Producer | Consumers |
| --- | --- | --- | --- | --- |
| `nivas.listing.v1` | listing id | `listing.changed` (`ListingSnapshot`, the public projection: a PRIVATE address has no street line and 2-dp coordinates) | listing | search, lead, engagement, monetization, analytics |
| `nivas.listing-views.v1` | listing id | `listing.viewed` | listing | search (trending), analytics, engagement (recently viewed) |
| `nivas.user.v1` | user id | `user.registered`, `user.updated` (`UserChanged`, including `enabled` and `emailVerified`; `deleted` once the owner deleted the account, on which engagement deletes the saved data and notification the messages and preferences, while an admin deactivation is `enabled=false` only and deletes nothing) | identity | listing, lead, engagement, notification |
| `nivas.lead.v1` | lead id | `lead.created`, `lead.updated` (`LeadEvent`, with `source` ENQUIRY or CONTACT_REVEAL, `phoneVerified`, `promotionToken`) | lead | analytics |
| `nivas.billing.v1` | user id | `billing.order-paid`, `billing.entitlement-changed` | monetization | listing (quota) |
| `nivas.notification.v1` | recipient id | `notification.requested` (commands: template id, channel, params, dedupe key) | identity, listing, lead, engagement, monetization, analytics | notification |
| `nivas.promotion.v1` | placement id | `promotion.recorded` (`PromotionEvent`: IMPRESSION or CLICK; WEB, INAPP, EMAIL) | notification (email impressions) | analytics |

Create `nivas.promotion.v1` before launch where the cluster does not auto-create
topics (launch-ops OPS-4).

## Migrations per service

Each service runs Flyway on start-up over `classpath:db/messaging` (the shared
outbox and inbox, `V0_1`) and its own `classpath:db/migration`. Applied
migrations are never edited (DEC-93); a fix that must run before an applied one
gets an intermediate number (`V1_1`, `V7_2`). One owner per service writes its
migrations.

| Service | Migrations (round 1 → round 2) |
| --- | --- |
| listing | V1 schema · V2 localities · V3 entitlement versions · V4 deferrable image positions · V5 expiry reminders · V6 cities, place slugs, aliases · V7 public ref, listing number, closed time · V7_1 ref backfill (Java) · V7_2 seller profile fields · V7_3 sitemap index · V8 verified reset · V9 reports · V10 media uploads · V11 moderation · V12 privacy and RERA (`address_visibility`, `contact_preference`, `conquest_opt_out`, PIN prefixes) · V13 Jaipur · V13_1 server-side GA `listing_published` · V14 description SimHash (publish checks) · V15 status before a takedown, photo link index · V16 disabled sellers |
| monetization | V1 schema · V2 refunds · V3 entitlement versions · V4 verified-only webhook event ids · V5 launch catalogue · V6 scope keys to slugs · V7 placement release and credit notes · V8 checkout idempotency · V9 gateway order fields and expiry · V10 placement moves · V11 billing details and GST · V12 billing notices · V13 GA purchases · V14 order closure and admin audit · V15 review-hold pauses |
| analytics | V1 schema · V2 lead versions · V3 promotion counts (`promotion_seen`, `placement_daily`) · V4 listing status days · V5 weekly digest |
| lead | V1 schema · V2 scoped idempotency keys · V3 user contacts · V4 contact reveals · V5 lead source and attribution · V6 enquiry notes · V7 listing ref for display · V8 retention indexes |
| identity | V1 schema · V2 password reset · V3 admin audit · V4 account deletion · V5 email verification and profile |
| notification | V1 schema · V2 SMS provider status · V3 DEAD deliveries · V4 notification preferences · V5 WhatsApp channel · V6 delivery retention index · V7 deleted recipients |
| engagement | V1 schema · V1_1 rename NONE frequencies · V2 alert frequency and channels · V3 alert sponsor exposures · V4 alert lease · V5 listing slug · V6 shortlist price alerts · V7 deleted users |

search, otp and the gateway have no database. The search index is rebuilt from
listing (`docs/runbooks/search-reindex.md`); round-1 data needs the one-off
steps in `docs/runbooks/launch-backfill.md`. Deploy lead-service with a
stop-start over its V5 (launch-ops OPS-6).

## The edge

The gateway is the only public entry point. **Deploy the services so that they
are reachable only through it** (private network or security group): several
controls rely on headers that only the gateway may set, and the gateway
removes any client-sent copy before routing.

| Concern | Rule |
| --- | --- |
| Routing | `services/gateway/src/main/resources/application.yml`, one route per service. Paths that live inside another service's tree (`/properties/*/leads`, `/properties/*/contact-reveal`, `/properties/*/similar`, `/seo/sitemap/buckets`, `/localities/*/reviews`) are ordered before that tree's catch-all. No route → 404 `not_found`. `/internal/**`, `/oauth2/**` and `/actuator/**` → 404 at the edge. `GatewayRoutingTest` pins every row. |
| Errors made by the gateway | `application/problem+json` with `type, title, status, detail, code, timestamp`: 404 `not_found`, 429 `rate_limited`, 502 `upstream_unavailable`. |
| `X-Robots-Tag: noindex` | On every response, errors and preflights included. API URLs are never search results. |
| Client address | Any client `X-Forwarded-For`, `Forwarded`, `X-Real-IP`, `X-Forwarded-Host/Proto/Port` is replaced with the address the gateway saw. With `NIVAS_ENV=production` the `production` profile sets `server.forward-headers-strategy=native` and trusts `X-Forwarded-For` only from `NIVAS_LB_CIDR_REGEX` (required there), so users behind the load balancer do not share one bucket. |
| Edge rate limit | 600 requests per minute per client IP (`NIVAS_EDGE_PERMITS`), fixed window in Redis, fails open. |
| Trusted server-side rendering | The website's server sends `X-Nivas-Edge-Key: $NIVAS_INTERNAL_API_KEY`. When it equals the gateway's `NIVAS_EDGE_TRUSTED_KEY` (constant-time compare of SHA-256 digests), the request uses one shared bucket of `NIVAS_EDGE_TRUSTED_PERMITS` (30,000 per minute) and the service receives `X-Nivas-Edge-Trusted: true`; `RateLimitSubject` then returns `edge:trusted`, which `RateLimiter` never limits (anonymous per-IP service limits do not apply). The key is always stripped; a client-sent `X-Nivas-Edge-Trusted` is always dropped; a wrong key is simply untrusted and never logged. Unset key: feature off. |
| Edge-only writes (DEC-88) | The edge key never lifts write limits, except for a fixed in-code allowlist (`EdgeFilter.EDGE_ONLY_WRITES`) of writes only the website's server makes: today only `POST /api/v1/analytics/promotion-clicks`. With the right key such a write is forwarded with `X-Nivas-Edge-Trusted: true` and gets its own bucket, keyed on the visitor address the web server forwards in `X-Nivas-Client-Ip` (honoured only with the key and only as a plain IP literal), `NIVAS_EDGE_CLICK_PERMITS` per minute (30); without that header all such clicks share `NIVAS_EDGE_CLICK_GLOBAL_PERMITS` (300). `X-Nivas-Client-Ip` is always stripped. A leaked key is bounded by analytics counting one click per signed token per 10 minutes. |
| Service trust | `/internal/**` → 404 at the edge; inside, a service token is required (internal calls above). Services never trust identity headers: each validates the bearer token against identity's JWKS. |
| Metrics | Actuator runs on `management.server.port` (`NIVAS_MANAGEMENT_PORT`, default 8180), which is never published. Prometheus scrapes the gateway there. The public port answers only `GET /actuator/health` with `{"status":"UP"}`. |

## Local stack

`infra/docker-compose.yml` runs the backing services (Postgres, Redis,
Elasticsearch, Kafka) and the local stand-ins for the vendors (DEC-13):

| Stand-in | Ports | What it replaces |
| --- | --- | --- |
| MinIO (`minio`) + one-shot `mc` | API 9000, console 9001 | S3-compatible photo storage. `mc` creates `nivas-uploads` (private; objects under `incoming/` expire after 7 days) and `nivas-media` (anonymous download), and the service's own access key limited to those two buckets (`infra/minio/`). CORS allows the web origins (`NIVAS_MINIO_CORS_ORIGINS`). |
| Mailpit (`mailpit`) | SMTP 1025, UI and API 8025 | The SMTP provider. Every email the stack sends is caught; `GET :8025/api/v1/messages` lists them. |

Every adapter and launch-switch variable (backlog §3.18) is passed through to
its service **only when set**. Without an env file nothing is set and each
service keeps its own default, which is off: logging email and SMS, uploads
disabled, paid plans off, the mock gateway, the three original placement
surfaces. `infra/env/local-stack` holds the local values (Mailpit, MinIO, paid
plans on with the mock, every surface on sale, `admin@nivas.demo` as the
bootstrap admin, the local edge key):

```
docker compose -f infra/docker-compose.yml up -d minio mc mailpit
docker compose -f infra/docker-compose.yml --env-file infra/env/local-stack --profile apps up -d --build
source scripts/env.sh stack     # the same values for services run on the host (localhost hosts)
```

Every credential in these files is a development value (`dev-only-…`, or the
pre-existing `dev-<service>-secret` client secrets that match identity's
`{noop}dev-…` defaults); the production guard refuses them. Token secrets are
not set locally: outside production each service uses the built-in
`dev-only` secret of each purpose, which the contract kit also signs with.

## Production configuration

Every service refuses to start with a configuration unfit for production.
`ProductionConfigGuard` (nivas-commons, an `EnvironmentPostProcessor`
registered in `META-INF/spring.factories`) runs after each service's own
configuration is loaded; the gateway has its own `GatewayProductionGuard`
because it does not depend on nivas-commons. Messages name the property or
variable, never its value.

| With `NIVAS_ENV=production` the guard refuses | Fix |
| --- | --- |
| Any effective value containing `dev-only`, `change-me` or `{noop}dev-`, or a `…secret` property starting `dev-` (reported by the variable whose default it is, e.g. "NIVAS_WEBHOOK_SECRET still has a development default") | Set the variable from the secret store |
| Empty `nivas.identity.signing-key` | `NIVAS_SIGNING_KEY` (PKCS#8 PEM), shared by every identity instance |
| `…log-otp-codes=true` | Unset `NIVAS_LOG_OTP_CODES` |
| `localhost`/`127.0.0.1` in allowed origins | `NIVAS_ALLOWED_ORIGINS` = the production web origins |
| A service URL (`nivas.services.*`, `nivas.client.token-uri`) on `localhost`/`127.0.0.1`, which is every one's default (DEC-115 d); the message names the variable, e.g. "NIVAS_IDENTITY_URL points at localhost" | Set each `NIVAS_<SERVICE>_URL` and `NIVAS_TOKEN_URI` the service reads |
| monetization: payment gateway `mock` or unset; a `rzp_test_` key id; the Razorpay gateway with an empty `NIVAS_RAZORPAY_KEY_ID`, `NIVAS_RAZORPAY_KEY_SECRET` or `NIVAS_RAZORPAY_WEBHOOK_SECRET` | `NIVAS_PAYMENT_GATEWAY=razorpay`, live `NIVAS_RAZORPAY_*` |
| Paid plans on with an empty GST variable | `NIVAS_GSTIN`, `NIVAS_GST_STATE_CODE`, `NIVAS_LEGAL_NAME`, `NIVAS_REGISTERED_ADDRESS` |
| SMTP with `NIVAS_SMTP_STARTTLS=false` on a port other than 465 | STARTTLS on, or implicit TLS on 465 |
| `NIVAS_MEDIA_UPLOADS_ENABLED=true` with a non-https `NIVAS_MEDIA_BASE_URL` | The CDN's https URL |
| notification-service without `NIVAS_POSTAL_ADDRESS` | The registered postal address (every email carries it) |
| notification-service with `NIVAS_EMAIL_PROVIDER=smtp` and an empty, non-https or localhost `NIVAS_SITE_URL` or `NIVAS_PUBLIC_API_URL` | The public https site and API URLs |
| Gateway (`GatewayProductionGuard`): `NIVAS_ENV` not exactly `production`; a set `NIVAS_EDGE_TRUSTED_KEY` that has a development value or is shorter than 32 characters; localhost in `NIVAS_ALLOWED_ORIGINS`. `NIVAS_LB_CIDR_REGEX` has no default in the production profile, so the gateway does not start without it | Real values |

In **every** environment except `local`, `test` and `ci` (and unset), paid plans
on the mock gateway are refused, and so is a property named like a secret
(`secret`, `password`, `pepper`) that still has its development value.

**What the guard does not check.** Everything not in the table above starts
cleanly when unset, by design: the adapters fall back to logging or off.
In particular email (`NIVAS_EMAIL_PROVIDER` stays `logging`), SMS (only a
warning; phone OTP then answers 503), photo uploads, WhatsApp, server-side GA,
**a blank `NIVAS_EDGE_TRUSTED_KEY`** (the trusted lane is simply off), and a
service URL that is set but wrong. An unset service URL falls back to
localhost and is refused (see the table), but a set one is not probed. A clean
start is therefore not proof that these are configured; the launch runbook's
post-start checks are. In production it warns for DEBUG/TRACE
logging, trace sampling above 0.2, SMS on the logging provider (phone OTP then
answers 503 `sms_unavailable`) and `NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false`.

Token secrets are enforced by `SignedTokens` itself: in production there is no
development fallback, a purpose whose secret is unset is left out (its
endpoints fail closed), a `dev-only`/`change-me` value refuses start-up, and
`nivas.tokens.required-purposes` (per service) refuses start-up when a needed
secret is missing.

Every variable a service reads (all services also take `NIVAS_ENV`; secrets
come from the secret store, never from files in this repository). The adapter
and launch-switch variables of backlog §3.18 all default to off; the vendor
variables have no production default. The table is generated from
`grep -rhoE 'NIVAS_[A-Z0-9_]+' services/<service>/src/main` (YAML, `@Value` and
`@ConfigurationProperties` defaults alike) plus the token secrets nivas-commons
reads; re-run it when a service gains a variable:

| Service | Variables |
| --- | --- |
| every service | `NIVAS_PORT`; with a database `NIVAS_DB_URL`, `NIVAS_DB_USER`, `NIVAS_DB_PASSWORD`; with Kafka `NIVAS_KAFKA_SERVERS`; with Redis `NIVAS_REDIS_HOST`, `NIVAS_REDIS_PORT`; `NIVAS_ALLOWED_ORIGINS` (CORS) |
| gateway | `NIVAS_ALLOWED_ORIGINS`, `NIVAS_EDGE_TRUSTED_KEY` (= web `NIVAS_INTERNAL_API_KEY`), `NIVAS_EDGE_TRUSTED_PERMITS`, `NIVAS_EDGE_PERMITS`, `NIVAS_EDGE_CLICK_PERMITS`, `NIVAS_EDGE_CLICK_GLOBAL_PERMITS`, `NIVAS_EDGE_MAX_REQUEST_SIZE` (every request body, default `10MB`; 413 `payload_too_large` above it, DEC-115 g), `NIVAS_LB_CIDR_REGEX`, `NIVAS_MANAGEMENT_PORT`, service URLs `NIVAS_<SERVICE>_URL` (`IDENTITY`, `LISTING`, `SEARCH`, `LEAD`, `ENGAGEMENT`, `MONETIZATION`, `ANALYTICS`, `NOTIFICATION`) |
| identity | `NIVAS_SIGNING_KEY`, `NIVAS_SIGNING_KEY_ID`, `NIVAS_CLIENT_<SERVICE>` (`{bcrypt}` hashes), `NIVAS_ADMIN_EMAILS` (optional), `NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL` (true), `NIVAS_OTP_URL`, `NIVAS_LOGIN_FAILURES_PER_ACCOUNT` (10), `NIVAS_LOGIN_FAILURES_PER_IP` (50), `NIVAS_REGISTER_PER_IP_HOUR` (20) |
| every service calling another | `NIVAS_CLIENT_SECRET`, `NIVAS_TOKEN_URI`, `NIVAS_JWKS_URI` |
| otp | `NIVAS_OTP_PEPPER`, `NIVAS_NOTIFICATION_URL` (synchronous OTP send; default `http://localhost:8088`, not checked by the guard: unset in production, every code answers 503 `sms_unavailable`) |
| listing | `NIVAS_SEARCH_URL` (F-26 price-outlier check; default `http://localhost:8083`; unreachable means the check is silently skipped), `NIVAS_IDENTITY_URL` (identity's phone check for reporters, DEC-108 b; default `http://localhost:8081`; unreachable = not verified, so reports from just-verified reporters do not count towards auto-hide), `NIVAS_MONETIZATION_URL` (the seller's plan before a publish is refused as over the limit; default `http://localhost:8086`; unreachable = refused until the purchase event arrives), `NIVAS_MEDIA_UPLOADS_ENABLED`, `NIVAS_MEDIA_S3_ENDPOINT/PRESIGN_ENDPOINT/REGION/PATH_STYLE/ACCESS_KEY/SECRET_KEY`, `NIVAS_MEDIA_BUCKET_UPLOADS`, `NIVAS_MEDIA_BUCKET_PUBLIC`, `NIVAS_MEDIA_BASE_URL`, `NIVAS_MEDIA_ORPHAN_TTL`, `NIVAS_IMAGE_URL_HOSTS`, `NIVAS_RERA_REQUIRED_STATES`, `NIVAS_REPORT_ACK_SLA`, `NIVAS_GA_MP_ENABLED`, `NIVAS_GA_MEASUREMENT_ID`, `NIVAS_GA_API_SECRET`, `NIVAS_GA_MP_BASE_URL` |
| search | `NIVAS_ES_URIS`, `NIVAS_LISTING_URL`, `NIVAS_MONETIZATION_URL`, `NIVAS_PROMOTION_TOKEN_SECRET` (+ `_PREVIOUS`), `NIVAS_TRENDING_MIN_VIEWS` (20), `NIVAS_TRENDING_MIN_LISTINGS` (4), `NIVAS_PROMOTED_TIMEOUT` (PT0.3S), `NIVAS_PROMOTED_PLACEMENT_CACHE_TTL` (PT30S), `NIVAS_PLACES_REFRESH` (PT5M) |
| analytics | `NIVAS_PROMOTION_TOKEN_SECRET` (+ `_PREVIOUS`), `NIVAS_PROMOTION_IP_EVENTS_PER_MINUTE` (120), `NIVAS_WEEKLY_DIGEST_ENABLED` (true), `NIVAS_WEEKLY_DIGEST_CRON` (Monday 09:00 IST) |
| lead | `NIVAS_LISTING_URL`, `NIVAS_OTP_URL`, `NIVAS_IDENTITY_URL` (the phone-verified check before a reveal or enquiry) — each defaults to localhost, and with `NIVAS_ENV=production` lead refuses to start while any of the three points at localhost, 127.x, `[::1]` or 0.0.0.0; `NIVAS_LEAD_PHONE_CHECK_TIMEOUT` (1s; identity's answer, after which the check fails closed), `NIVAS_LEAD_PHONE_CHECK_REPLICA_WAIT` (2s; how long lead waits for its own copy to catch up after identity says verified, then answers 503 `temporarily_unavailable`), `NIVAS_LEAD_VERIFY_SECRET` (+ `_PREVIOUS`), `NIVAS_LEAD_OTP_REQUIRED` (false), `NIVAS_SMS_PROVIDER` (read to tell whether phone OTP can work) |
| engagement | `NIVAS_LISTING_URL`, `NIVAS_SEARCH_URL`, `NIVAS_UNSUBSCRIBE_TOKEN_SECRET` (+ `_PREVIOUS`), `NIVAS_ALERT_DIGEST_CRON` (daily 08:00 IST), `NIVAS_ALERT_WEEKLY_DAY` (MONDAY) |
| notification | `NIVAS_SITE_URL`, `NIVAS_PUBLIC_API_URL` (unsubscribe and SMS callback links), `NIVAS_POSTAL_ADDRESS`, `NIVAS_UNSUBSCRIBE_TOKEN_SECRET`, `NIVAS_SMS_CALLBACK_SECRET` (+ `_PREVIOUS`), `NIVAS_LOG_OTP_CODES` (false; refused in production), `NIVAS_EMAIL_PROVIDER`, `NIVAS_SMTP_HOST/PORT/USERNAME/PASSWORD/STARTTLS/AUTH`, `NIVAS_EMAIL_FROM`, `NIVAS_EMAIL_REPLY_TO`, `NIVAS_NOTIFY_MAX_ATTEMPTS`, `NIVAS_SMS_PROVIDER`, `NIVAS_SMS_BASE_URL`, `NIVAS_SMS_ACCOUNT_SID`, `NIVAS_SMS_API_KEY`, `NIVAS_SMS_API_TOKEN`, `NIVAS_SMS_SENDER_ID`, `NIVAS_SMS_DLT_ENTITY_ID`, `NIVAS_SMS_DLT_TEMPLATE_IDS`, `NIVAS_SMS_DAILY_CAP`, `NIVAS_WHATSAPP_ENABLED`, `NIVAS_WHATSAPP_API_BASE`, `NIVAS_WHATSAPP_PHONE_NUMBER_ID`, `NIVAS_WHATSAPP_TOKEN`, `NIVAS_WHATSAPP_APP_SECRET`, `NIVAS_WHATSAPP_VERIFY_TOKEN` (optional; without it Meta's webhook subscription check gets 403, so delivery statuses never arrive), `NIVAS_WHATSAPP_TEMPLATES`, `NIVAS_WHATSAPP_DAILY_CAP` (2000), `NIVAS_WHATSAPP_WEBHOOK_MAX_BYTES` (65536; a larger delivery-status webhook body answers 413) |
| monetization | `NIVAS_LISTING_URL`, `NIVAS_ANALYTICS_URL`, `NIVAS_PAYMENT_GATEWAY` (`nivas.payments.gateway`), `NIVAS_RAZORPAY_KEY_ID`, `NIVAS_RAZORPAY_KEY_SECRET`, `NIVAS_RAZORPAY_WEBHOOK_SECRET`, `NIVAS_RAZORPAY_BASE_URL`, `NIVAS_RAZORPAY_CONNECT_TIMEOUT` (PT2S), `NIVAS_RAZORPAY_READ_TIMEOUT` (PT10S), `NIVAS_WEBHOOK_SECRET`, `NIVAS_WEBHOOK_MAX_BYTES` (64 KB), `NIVAS_REJECTED_WEBHOOKS_PER_MINUTE` (30), `NIVAS_PAID_PLANS_ENABLED`, `NIVAS_PLACEMENT_SURFACES_LIVE`, `NIVAS_EMAIL_PROVIDER`, `NIVAS_ORDER_PENDING_TTL` (PT30M), `NIVAS_ORDER_EXPIRY_INTERVAL` (PT1M), `NIVAS_ORDER_RECONCILE_AFTER` (PT2M), `NIVAS_ORDER_RECONCILE_INTERVAL` (PT5M), `NIVAS_GSTIN`, `NIVAS_GST_STATE_CODE`, `NIVAS_LEGAL_NAME`, `NIVAS_REGISTERED_ADDRESS`, `NIVAS_GA_MP_ENABLED`, `NIVAS_GA_MEASUREMENT_ID`, `NIVAS_GA_API_SECRET`, `NIVAS_GA_MP_BASE_URL` |

## The write path

Publishing a listing is the case everything else is designed around. The listing
and its event must commit together, or search silently diverges from the truth.

```mermaid
sequenceDiagram
    autonumber
    actor Owner
    participant API as PropertyService (listing)
    participant PG as Postgres (listing db)
    participant Relay as OutboxRelay
    participant K as Kafka
    participant IDX as ListingIndexer (search)
    participant ES as Elasticsearch

    Owner->>API: PATCH /properties/{id}/status ACTIVE

    rect rgb(232, 240, 254)
        Note over API,PG: ONE transaction — this is the whole point
        API->>PG: UPDATE properties SET status='ACTIVE' (flush → new version)
        API->>PG: INSERT INTO outbox_events (full snapshot, that version)
    end
    API-->>Owner: 200 (search not updated yet)

    loop every second
        Relay->>PG: SELECT … FOR UPDATE SKIP LOCKED
        Note right of Relay: SKIP LOCKED lets every<br/>instance poll concurrently
        Relay->>K: publish (key = listing id)
        Relay->>PG: mark PUBLISHED
    end

    K->>IDX: ListingChanged (snapshot)
    Note right of IDX: search has no database<br/>connection: the snapshot<br/>is the whole input
    IDX->>ES: index, version = snapshot version
    Note right of ES: External versioning rejects<br/>a late older event
    IDX->>K: acknowledge
```

If the process dies between steps 3 and 4, the event is still in the outbox and
is retried. If it dies after publishing but before acknowledging, the event is
redelivered, and external versioning makes that a no-op rather than a
corruption: a snapshot older than the indexed one is rejected, so the index
converges on the newest write whatever order events arrive in. A listing that
stops being live is kept as a tombstone rather than deleted, for the same reason.

The cost is that search is *eventually* consistent: a listing is typically
searchable a second or two after publishing. For a property portal that is
invisible. For seat booking it would be unacceptable, and this would be the
wrong design.

## The read path

```mermaid
sequenceDiagram
    autonumber
    actor Visitor
    participant API as PropertyController
    participant RD as Redis
    participant PG as Postgres
    participant K as Kafka

    Visitor->>API: GET /properties/{id}

    API->>RD: GET nivas:cache:property-detail::{id}
    alt cached
        RD-->>API: payload
    else miss
        API->>PG: SELECT … (single query, entity graph)
        PG-->>API: listing
        API->>RD: SETEX 10m
    end

    API->>RD: SETNX seen:{id}:{viewer} 30m
    alt first view in the window
        API->>RD: HINCRBY pending views
        API-->>K: ListingViewed (search: trending, analytics, engagement)
    end
    API-->>Visitor: 200

    Note over RD,PG: every 30s
    RD->>PG: RENAME + batched UPDATE … view_count + delta
```

Counting a view as a relational write would put a row lock on the most popular
listings and turn the busiest read in the product into a write on the primary.
Accumulating in Redis and folding down in batches makes the counter approximate
— fine for a ranking signal, wrong for anything billed.

`RENAME` before reading matters: read-then-delete would drop every view recorded
between the two calls. The snapshot is only discarded once the counts are
durably in Postgres, and folded back on failure.

## Places

listing-service owns the places registry (`V6__cities_and_place_slugs.sql`,
package `com.nivas.place`):

- `cities`: slug (lowercase, unique), name (unique in any case), state, centre,
  `active`. Seeded from the cities the localities already named.
- `localities` keeps its global `slug` (`bengaluru-koramangala`, the API and
  search key) and gains `city_id` and `url_slug` (`koramangala`, unique within
  the city). A locality inserted without them is attached to its city by name
  by a trigger, which registers the city if it is new.
- `place_slug_redirects`: old or alternative names. City aliases
  (`bangalore`, `gurgaon`, `bombay`, `madras`, `new-delhi`) are seeded; renames
  add rows. The resolver answers `MOVED` for them and the web redirects.
- `place_reference.version`: bumped by triggers on any change to the three
  tables.

`PlaceDirectory` holds the whole registry in memory and checks the version every
`nivas.places.refresh-interval` (30 s), reloading only when it moved. The version
is the ETag (`W/"places-v{n}"`) of `/api/v1/places/*` and `/api/v1/localities*`,
which are `public, max-age=3600`, and the `version` of `/internal/places`
(service token; read by search-service, with an additive `aliases` array).
Listing writes validate `city` through the same directory.

## Privacy rules

These hold in every service and on the web; a change that weakens one needs a
new decision.

- **No seller phone in any public payload** (DEC-01). Listing, search, SEO and
  snapshot payloads never carry a seller's phone or email. A number is revealed
  only by `POST /properties/{id}/contact-reveal`, only to a signed-in user with
  an OTP-verified phone, rate-limited, and every reveal is recorded as a lead.
- **Only a verified number is ever revealed** (DEC-64). A seller whose current
  phone is not OTP-verified is treated as having no phone: 403
  `seller_enquiries_only`, no lead, no quota taken, and the address and WhatsApp
  link are withheld with it. Enquiries stay open to every seller. A seller who
  chose ENQUIRY_ONLY (F-46) is never revealed either.
- **No phone number disguised as a RERA id** (DEC-82, DEC-82a). A RERA id is
  shown and accepted only if it has a letter and a digit, uses letters, digits,
  `/`, `-` and spaces, is 5–40 characters, and no run of neighbouring digit
  groups reads as an Indian mobile number. The web and listing-service apply the
  identical rule (API 400 `invalid_parameter`).
- **The snapshot is the public projection.** With `addressVisibility=PRIVATE`
  the street line is null and coordinates are rounded to 2 dp in every event and
  public read; only the reveal (`/internal/listings/{id}/contact`, fails closed)
  hands the address to a verified seeker.
- **No personal data in URLs, logs, analytics or JSON-LD.** IDs in URLs are
  random refs; logs mask addresses and never carry OTP codes, tokens, API keys
  or presigned URLs; GA events (web and server-side) carry ids and categories,
  never names, phones or emails; the server-side GA senders send only GA's own
  client id, and only when the browser sent it with analytics consent.
  Promotion counts hold a random page-view id for 48 h and nothing else about
  the viewer.
- **Enquiries and records of numbers shown are deleted after 24 months**, as the
  website's privacy policy says. A daily job in lead-service deletes leads (with
  their notes) 24 months after they were made and `contact_reveals` 24 months
  after the number was last shown (`nivas.lead.retention`); one in
  notification-service deletes every delivery of that age with its in-app item
  (`nivas.notification.retention`), because lead alerts repeat the buyer's name,
  phone and message. Outbox events parked as FAILED go at the same age. A lead
  leaves the seller's CRM, export and reminders with its row; analytics keeps
  its counts (`lead_facts` has ids, status and times only).

## Payments lifecycle

monetization owns orders end to end ([ADR 0007](adr/0007-payments-and-webhooks.md),
tech-design §A5.3, DEC-92).

```
PENDING ──captured──▶ PAID
   │ └─declined / amount mismatch─▶ FAILED ──captured──▶ PAID
   │                                  │ └─retry─▶ CANCELLED ("retried"; one retry per order)
   ├─ TTL (NIVAS_ORDER_PENDING_TTL) ─▶ EXPIRED ◀─ TTL ─┘
   └─ buyer cancels ─▶ CANCELLED
```

- **Only a verified webhook or a server-side reconciliation marks an order
  paid.** Webhook event ids are claimed in the webhook's own transaction;
  reconciliation asks the gateway about PENDING orders after 2 minutes, and
  about orders closed unpaid within the last 24 h, at most hourly each.
- **A capture that cannot be honoured is refunded, never stranded:** on an
  EXPIRED, CANCELLED or retried order, when the slots sold while the buyer was
  paying, or when the listing is no longer live (`listing_closed`, DEC-92 d).
- **Coupons:** a declined or mismatched payment keeps its coupon use; the use is
  released when the order expires or is cancelled, and moves to the new order on
  a retry.
- **On PAID,** in one transaction: entitlements or placements, a GST invoice,
  `order.paid` and `entitlement.changed` on `nivas.billing.v1`, the buyer's
  notices (IN_APP and EMAIL), and the server-side GA purchase when consented.
- **Placements after payment** (DEC-55 as amended by DEC-96): a closed listing
  releases its placements with a pro-rata credit note; a review hold pauses
  them (slot kept, not served) and the held days are credited when the hold
  ends; the end date never moves. An admin cancel requires a reason and is
  written to `admin_audit`.
- Paid plans are off (`NIVAS_PAID_PLANS_ENABLED=false`, 409
  `paid_plans_disabled`) and each surface is off sale
  (`NIVAS_PLACEMENT_SURFACES_LIVE`) until its UAT rows pass.

## Launch runbook order

1. **Secrets and vendors** in the production secret store (launch-ops OPS-2,
   backlog §14). The production guard **refuses to start** only on what the
   "Production configuration" table lists: a development value in any secret,
   a token secret a service needs but lacks (`nivas.tokens.required-purposes`),
   an empty `NIVAS_SIGNING_KEY`, the mock gateway, a Razorpay
   test key or empty Razorpay key id, key secret or webhook secret, paid plans
   without the GST variables, SMTP with STARTTLS off on a port other than 465,
   SMTP without public https `NIVAS_SITE_URL` and `NIVAS_PUBLIC_API_URL`,
   uploads without an https `NIVAS_MEDIA_BASE_URL`, notification without
   `NIVAS_POSTAL_ADDRESS`, localhost origins, a service URL left on its
   localhost default, and at the gateway a development or short edge key and a
   missing `NIVAS_LB_CIDR_REGEX`. Everything else is **optional and not
   checked**, and a service starts cleanly without it: SMTP (with SPF, DKIM and
   DMARC), the SMS provider and DLT ids, S3 credentials and buckets, WhatsApp,
   GA Measurement Protocol, and the edge key: gateway `NIVAS_EDGE_TRUSTED_KEY`,
   which must equal the web's `NIVAS_INTERNAL_API_KEY` and be at least 32
   characters. Set them by these exact names. Service URLs that matter even
   though a wrong one only degrades quietly:
   - `NIVAS_IDENTITY_URL` for **listing** (reporter phone check) and **lead**
     (reveal and enquiry phone check, DEC-109): identity unreachable = not
     verified, so a just-verified user's report does not count and their
     reveal is refused;
   - `NIVAS_SEARCH_URL` for listing (the price-outlier check is skipped);
   - `NIVAS_MONETIZATION_URL` for listing (a publish within a second of buying
     a plan is refused).
2. **Kafka topics**, including `nivas.promotion.v1` if the cluster does not
   auto-create (OPS-4).
3. **Deploy and migrate**: every service applies its own migrations on start;
   lead-service with a stop-start over V5 (OPS-6). A fresh production database
   gets no demo or UAT data (DEC-07).
4. **Backfill replicas and the index** (OPS-3), all through the gateway as an
   ADMIN (`docs/runbooks/launch-backfill.md`): listing snapshot republish
   (`POST /api/v1/admin/listings/snapshots/republish`), user republish
   (`POST /api/v1/admin/users/republish`), wait for consumers to catch up, then
   the search rebuild (`POST /api/v1/admin/index/rebuild`,
   `docs/runbooks/search-reindex.md`).
5. **Post-start checks and smoke**, because a clean start does not prove the
   optional settings are in place:
   - each service's `/actuator/health/readiness`, read on the service itself
     (the gateway blocks `/actuator/**`), shows `email`, `sms` and `whatsapp` (notification), `media`
     (listing) and `payments` (monetization) as `enabled` or `disabled`
     exactly as intended;
   - a server-side request from the website carrying `X-Nivas-Edge-Key` is not
     rate-limited at the per-IP limit (600 per minute), which proves
     `NIVAS_EDGE_TRUSTED_KEY` and `NIVAS_INTERNAL_API_KEY` match;
   - a phone OTP request reaches the SMS provider (otp's
     `NIVAS_NOTIFICATION_URL`) and listing's publish check reaches search
     (`NIVAS_SEARCH_URL`);
   - listing and lead reach identity (`NIVAS_IDENTITY_URL`): a user who has
     just verified their phone can reveal a contact at once (lead), and
     listing logs no "Identity did not confirm the reporter's phone" warning;
   - QA1-M read-only production smoke, after every deploy.
6. **Switch features on one at a time**, each after its UAT rows pass on
   staging: email (`NIVAS_EMAIL_PROVIDER=smtp`), SMS, photo uploads, paid plans
   (`NIVAS_PAID_PLANS_ENABLED`, then `NEXT_PUBLIC_PAID_PLANS` after UAT-237),
   then each placement surface into `NIVAS_PLACEMENT_SURFACES_LIVE` (OPS-5).
   Server-side GA (`NIVAS_GA_MP_ENABLED`) once the GA4 property and its
   conversions exist.
7. **SEO and analytics last**: production domain, Search Console and sitemap
   submission, GA4 settings (OPS-1).

## Where each store earns its place

| Store | Holds | Why not elsewhere |
| --- | --- | --- |
| **Postgres** | Each service's own database: listings, users, leads, saved searches, orders, outbox and inbox tables | Transactions, foreign keys, unique constraints. Lead idempotency and ownership would be application-level guesses anywhere else. |
| **Elasticsearch** | One flat document per ACTIVE listing | Faceted aggregations returned with every query, geo filters, analyzers. Postgres makes you hand-roll each facet as its own slow query. |
| **Redis** | Refresh tokens, cached payloads, rate-limit windows, view counters | Keyed lookups with natural expiry. `SETEX` gives cleanup for free; Postgres would need a table and a job. |
| **Kafka** | Events between services | Decouples producers from every consumer, keeps per-aggregate ordering via the partition key, and lets a new consumer replay history. |

## What is deliberately not here

- **No CQRS framework, no event sourcing.** The outbox gives the one guarantee
  that was actually needed. Event sourcing would mean rebuilding state from a
  log, which nothing here requires.
- **No distributed transactions.** Checkout books placements and grants
  entitlements in one local transaction, because both live in
  `monetization-service`. Boundaries were drawn around transactions, so no
  saga or two-phase commit was needed.
- **No service mesh, no Kubernetes manifests.** They would demonstrate YAML, not
  engineering.
