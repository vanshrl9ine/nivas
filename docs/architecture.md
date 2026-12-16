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
