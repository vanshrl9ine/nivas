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
| Payment gateway `mock` or unset; a `rzp_test_` key id | `NIVAS_PAYMENT_GATEWAY=razorpay`, live `NIVAS_RAZORPAY_*` |
| Paid plans on with an empty GST variable | `NIVAS_GSTIN`, `NIVAS_GST_STATE_CODE`, `NIVAS_LEGAL_NAME`, `NIVAS_REGISTERED_ADDRESS` |
| SMTP with `NIVAS_SMTP_STARTTLS=false` on a port other than 465 | STARTTLS on, or implicit TLS on 465 |
| `NIVAS_MEDIA_UPLOADS_ENABLED=true` with a non-https `NIVAS_MEDIA_BASE_URL` | The CDN's https URL |
| notification-service without `NIVAS_POSTAL_ADDRESS` | The registered postal address (every email carries it) |
| Gateway: a development `NIVAS_EDGE_TRUSTED_KEY`; localhost origins; `NIVAS_LB_CIDR_REGEX` unset | Real values |

In **every** environment except `local`, `test` and `ci` (and unset), paid plans
on the mock gateway are refused. In production it warns for DEBUG/TRACE
logging, trace sampling above 0.2, SMS on the logging provider (phone OTP then
answers 503 `sms_unavailable`) and `NIVAS_ADMIN_REQUIRE_VERIFIED_EMAIL=false`.

Token secrets are enforced by `SignedTokens` itself: in production there is no
development fallback, a purpose whose secret is unset is left out (its
endpoints fail closed), a `dev-only`/`change-me` value refuses start-up, and
`nivas.tokens.required-purposes` (per service) refuses start-up when a needed
secret is missing.

Production variables (all services take `NIVAS_ENV=production`; secrets come
from the secret store, never from files in this repository):

| Service | Variables |
| --- | --- |
| gateway | `NIVAS_ALLOWED_ORIGINS`, `NIVAS_EDGE_TRUSTED_KEY` (= web `NIVAS_INTERNAL_API_KEY`), `NIVAS_EDGE_TRUSTED_PERMITS`, `NIVAS_EDGE_PERMITS`, `NIVAS_LB_CIDR_REGEX`, `NIVAS_MANAGEMENT_PORT`, service URLs `NIVAS_<SERVICE>_URL` |
| identity | `NIVAS_SIGNING_KEY`, `NIVAS_SIGNING_KEY_ID`, `NIVAS_CLIENT_<SERVICE>` (`{bcrypt}` hashes), `NIVAS_ADMIN_EMAILS` (optional) |
| every service calling another | `NIVAS_CLIENT_SECRET`, `NIVAS_TOKEN_URI`, `NIVAS_JWKS_URI` |
| otp | `NIVAS_OTP_PEPPER` |
| listing | `NIVAS_MEDIA_UPLOADS_ENABLED`, `NIVAS_MEDIA_S3_ENDPOINT/REGION/PATH_STYLE/ACCESS_KEY/SECRET_KEY`, `NIVAS_MEDIA_BUCKET_UPLOADS`, `NIVAS_MEDIA_BUCKET_PUBLIC`, `NIVAS_MEDIA_BASE_URL`, `NIVAS_MEDIA_ORPHAN_TTL`, `NIVAS_IMAGE_URL_HOSTS`, `NIVAS_RERA_REQUIRED_STATES`, `NIVAS_REPORT_ACK_SLA`, `NIVAS_GA_MP_ENABLED`, `NIVAS_GA_MEASUREMENT_ID`, `NIVAS_GA_API_SECRET`, `NIVAS_GA_MP_BASE_URL` |
| search | `NIVAS_PROMOTION_TOKEN_SECRET` (+ `_PREVIOUS`), `NIVAS_TRENDING_MIN_VIEWS`, `NIVAS_TRENDING_MIN_LISTINGS` |
| analytics | `NIVAS_PROMOTION_TOKEN_SECRET` (+ `_PREVIOUS`) |
| lead | `NIVAS_LEAD_VERIFY_SECRET` (+ `_PREVIOUS`), `NIVAS_LEAD_OTP_REQUIRED` |
| engagement | `NIVAS_UNSUBSCRIBE_TOKEN_SECRET` (+ `_PREVIOUS`), `NIVAS_ALERT_DIGEST_CRON` |
| notification | `NIVAS_SITE_URL`, `NIVAS_POSTAL_ADDRESS`, `NIVAS_UNSUBSCRIBE_TOKEN_SECRET`, `NIVAS_SMS_CALLBACK_SECRET` (+ `_PREVIOUS`), `NIVAS_EMAIL_PROVIDER`, `NIVAS_SMTP_HOST/PORT/USERNAME/PASSWORD/STARTTLS`, `NIVAS_EMAIL_FROM`, `NIVAS_EMAIL_REPLY_TO`, `NIVAS_NOTIFY_MAX_ATTEMPTS`, `NIVAS_SMS_PROVIDER`, `NIVAS_SMS_BASE_URL`, `NIVAS_SMS_ACCOUNT_SID`, `NIVAS_SMS_API_KEY`, `NIVAS_SMS_API_TOKEN`, `NIVAS_SMS_SENDER_ID`, `NIVAS_SMS_DLT_ENTITY_ID`, `NIVAS_SMS_DLT_TEMPLATE_IDS`, `NIVAS_SMS_DAILY_CAP`, `NIVAS_WHATSAPP_ENABLED`, `NIVAS_WHATSAPP_API_BASE`, `NIVAS_WHATSAPP_PHONE_NUMBER_ID`, `NIVAS_WHATSAPP_TOKEN`, `NIVAS_WHATSAPP_APP_SECRET`, `NIVAS_WHATSAPP_TEMPLATES` |
| monetization | `NIVAS_PAYMENT_GATEWAY`, `NIVAS_RAZORPAY_KEY_ID/KEY_SECRET/WEBHOOK_SECRET/BASE_URL`, `NIVAS_WEBHOOK_SECRET`, `NIVAS_PAID_PLANS_ENABLED`, `NIVAS_PLACEMENT_SURFACES_LIVE`, `NIVAS_EMAIL_PROVIDER`, `NIVAS_ORDER_PENDING_TTL`, `NIVAS_GSTIN`, `NIVAS_GST_STATE_CODE`, `NIVAS_LEGAL_NAME`, `NIVAS_REGISTERED_ADDRESS`, `NIVAS_GA_MP_ENABLED`, `NIVAS_GA_MEASUREMENT_ID`, `NIVAS_GA_API_SECRET`, `NIVAS_GA_MP_BASE_URL` |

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
