# Nivas

A property search platform, built backend-first, as ten services behind one
gateway.

Each service owns its own database and talks to the others through events, so
search can scale independently of listing writes, payments run with a small
blast radius, and enquiries keep working when search is down. Postgres is the
system of record for each service. Elasticsearch serves search and is fed by a
**transactional outbox**, so it can always be rebuilt. Redis handles caching,
distributed rate limiting and view counting. Paid promotion is modelled as slot
inventory that Postgres itself refuses to double-book.

```mermaid
flowchart LR
    WEB["Next.js<br/><i>nivas-web</i>"] -->|REST| GW["gateway"]
    GW --> ID["identity · otp"]
    GW --> LST["listing"]
    GW --> SRCH["search"]
    GW --> OTHER["lead · engagement · monetization<br/>analytics · notification"]

    LST -->|"write + outbox row<br/><b>one transaction</b>"| PG[("Postgres<br/>one db per service")]
    PG -->|"relay, SKIP LOCKED"| KFK{{Kafka}}
    KFK -->|"listing snapshot"| SRCH
    KFK --> OTHER
    SRCH -->|"upsert, external version"| ES[("Elasticsearch<br/><b>derived index</b>")]

    classDef store fill:#e8f0fe,stroke:#4285f4,color:#1a1a1a
    classDef derived fill:#fef7e0,stroke:#f9ab00,color:#1a1a1a
    class PG store
    class ES derived
```

The service boundaries, and the rules that stop them turning into a distributed
monolith, are in [ADR 0008](docs/adr/0008-microservices.md).
Sequence diagrams for the write and read paths are in
[`docs/architecture.md`](docs/architecture.md).

**New here?** [`docs/system-design.md`](docs/system-design.md) explains the whole
system from first principles — every decision stated as the problem, the obvious
solution, why it breaks, and what this one costs.

## Why it is built this way

**The listing write and the search update cannot be allowed to disagree.**
Writing to Postgres and then to Elasticsearch is a dual write: if the second call
fails, a listing exists but is unfindable, and nothing ever notices. Instead every
listing change writes an `outbox_events` row *in the same transaction*. A relay
polls that table with `FOR UPDATE SKIP LOCKED` — so it is safe to run on every
node — and publishes to Kafka. The event carries the full listing snapshot, taken after the
flush, so it holds the committed row version. The search service has no
connection to the listing database at all: it writes the snapshot to
Elasticsearch with an **external version**, so a redelivered or out-of-order
event is rejected by the index rather than reinstating stale data.

**Search quality lives in the mapping, not in the query.** The index is authored
as JSON — edge-ngram autocomplete with a separate search analyzer, search-time
synonym graphs, a completion suggester with a city context, `scaled_float` prices,
a `geo_point`. It is `dynamic: strict`, so a field the mapping does not know about
fails the write instead of being silently indexed with a guessed type.

**Filters never touch the score.** Only free text goes in the `must` clause;
price, bedrooms, city and geo all go in `filter`, where they are unscored and
cacheable. An exact price match is not "more relevant".

**Reads do not become writes.** A detail-page view is the highest-frequency
operation in the product. Incrementing a counter column per view would put a row
lock on the most popular listings. Views accumulate in Redis and a scheduled job
folds them back in batches.

**Alerts remember what they already said.** A saved search stores the search
request verbatim as `jsonb`, so replaying it runs the exact query the user built.
Each carries a watermark — the instant it last notified — and the next run asks
only for listings published after it. Without that, every tick re-sends the same
listings, which is how a product gets marked as spam.

**A position on a page is inventory, not a flag.** See below.

## Making money from it

Every seller gets one free listing. Packs raise that limit; promotions buy
position for a period. The interesting part is not the pricing — it is that
**paid position is modelled as finite inventory**, so the guarantees a seller
bought are enforced by the database rather than by rules the render path has to
remember.

```mermaid
flowchart LR
    SELLER["Seller"] -->|"POST /checkout"| ORD["Order<br/><i>PENDING</i>"]
    ORD -->|"hosted checkout<br/><b>no card data reaches us</b>"| GW["Payment gateway"]
    GW -->|"signed webhook"| HOOK["Webhook<br/><i>HMAC + replay check</i>"]
    HOOK -->|"verified once"| FUL["Fulfil"]
    FUL -->|"LISTING pack"| SUB["Subscription<br/><i>raises the quota</i>"]
    FUL -->|"BOOST / MAXIMIZER"| SLOT["Placements<br/><i>slots, per city, per period</i>"]
    SLOT -->|"EXCLUDE USING gist"| PGX[("Postgres<br/><b>cannot double-book</b>")]
    SLOT --> HOME["City home page<br/><i>takeover is derived</i>"]

    classDef guard fill:#fce8e6,stroke:#d93025,color:#1a1a1a
    class HOOK,PGX guard
```

**One listing free, and the gate is on publish.** The quota counts what is *live*,
not what was ever created, so archiving frees a slot. Publishing past the limit
returns a 409 whose message says what to do about it. Buying a smaller listing pack
while a paid plan is running replaces that plan when paid for, so checkout
refuses one with a 409 if it would leave more listings live than the new pack
allows.

**An Audience Maximizer is not a special case.** It buys *every* slot on a city's
home page. Exclusivity therefore needs no code — once the slots are gone there is
nothing left to sell — and the takeover the page renders is derived from whether
one listing holds them all, not stored as a flag that could disagree.

**The database refuses to sell the same slot twice.** A GIST exclusion constraint
over `(surface, city, slot_index)` with an overlapping `daterange` makes a double
booking unrepresentable. The application checks availability first so a buyer is
told "sold out" before paying, but that check is advisory: it and the insert are
not atomic, and only the constraint settles a race. See
[ADR 0006](docs/adr/0006-placement-slots.md).

**Nothing is granted until a signed webhook says so.** The client is never
believed. Every event is recorded — including ones whose signature failed, because
those are the ones worth inspecting — and a unique `(gateway, event_id)` makes a
replay inert. The default gateway is a mock that signs with real HMAC-SHA256, so
the whole flow runs locally with no account, no keys and no possibility of a real
charge. See [ADR 0007](docs/adr/0007-payments-and-webhooks.md).

**Paid placement is labelled as paid.** Sections carry `PROMOTED` or `ORGANIC`
from the API rather than leaving the client to infer it, so the distinction cannot
be quietly dropped in a template.

## What the seller sees

`/api/v1/analytics/overview` answers the question a seller actually has, which is
not "how many views" but "is that good, and which listing is the problem".

- Every figure carries the previous equivalent period. "412 views" means nothing;
  "412, up from 300" is actionable.
- **Enquiries per 100 views** is the number that measures a listing. It is `null`
  rather than `0` when nobody has looked yet — zero would read as a verdict on a
  listing that has not had its chance.
- A **needs attention** table: live listings people are seeing and nobody is
  enquiring about. Usually the price or the photos.
- The daily series is **gap-filled with zeroes**, because a chart that
  interpolates between two distant points draws steady traffic on days that had
  none.
- **Price against the market** — quartiles over comparable live listings, same
  city, listing type and bedroom count, from the analytics service's own copy of
  live listings (built from events, so dashboards never query another service). Percentiles rather
  than a mean: property prices are heavily right-skewed and an average is dragged
  around by a handful of penthouses. Below three comparables it says so instead of
  describing the sample.

Views and enquiry counts are commercially sensitive, so ownership is checked in
the service rather than trusted from a path parameter.

## Running it

Requires JDK 21 and Docker.

Everything in containers:

```bash
docker compose -f infra/docker-compose.yml --profile apps up -d --build
```

Or the backing services in Docker and the services on the host, which is
quicker to iterate on:

```bash
source scripts/env.sh                              # puts JDK 21 on PATH
docker compose -f infra/docker-compose.yml up -d   # postgres, redis, elasticsearch, kafka
./mvnw -q -DskipTests install                      # build the platform libraries once
./mvnw -pl services/identity-service spring-boot:run   # one terminal per service
```

Start `identity-service` first: the others fetch its signing keys. Each service
runs on its own port and defaults to `localhost` for everything it needs.

Add observability, or Kibana:

```bash
docker compose -f infra/docker-compose.yml --profile observability up -d
```

| What | Where |
| --- | --- |
| API (through the gateway) | http://localhost:8080 |
| A service directly | http://localhost:8081 to 8089 (see the table in ADR 0008) |
| Swagger UI | `/swagger-ui.html` on each service's port |
| Health, metrics | `/actuator/health`, `/actuator/prometheus` on each service's port |
| Kibana (`--profile tools`) | http://localhost:5601 |
| Prometheus (`--profile observability`) | http://localhost:9090 |
| Grafana (`--profile observability`) | http://localhost:3001 |

Postgres creates one database per service on first start. Each service runs its
own Flyway migrations; listing seeds ~33 localities across eight cities, so
filters and facets have something to work with immediately.

Then load some listings:

```bash
python3 scripts/seed-demo.py
```

It talks to the public API rather than writing to Postgres directly — a direct
`INSERT` would produce listings that were never published through the state
machine, so no outbox event is written and nothing reaches the index. Going
through the API means it doubles as an end-to-end smoke test: it polls search
until the index catches up, and tells you which hop is stuck if it does not.
The free plan allows one live listing, so it first buys a 25-listing pack for
the owner and an agent account (checkout plus a signed mock webhook) and
splits the listings between them.

It prints demo credentials when it finishes. `python3 scripts/demo-billing.py`
then walks the paid flows: quota, upgrade, a city takeover and webhook replay.

Phone sign-in codes are masked in the logs. To test phone sign-in locally,
start the stack with `NIVAS_LOG_OTP_CODES=true docker compose ...` (or export
it before `spring-boot:run`) and read the code from the notification
service's log, e.g. `docker logs nivas-notification-service | grep sign-in`.

## Testing

```bash
./mvnw test      # unit tests for every service — fast, no Docker needed
./mvnw verify    # adds each service's integration tests against real containers
./mvnw -pl services/search-service -am verify   # one service and what it depends on
```

Unit tests cover the listing state machine, aggregate invariants, JWT handling,
and — usefully — the generated Elasticsearch query, by serialising it to JSON and
asserting on the DSL. That catches the search bugs that actually happen (a filter
drifting into the scoring clause, amenities becoming OR instead of AND) in
milliseconds rather than behind a container boot. A further test reflects over
`PropertyDocument` and checks every field exists in the hand-written mapping,
which is what keeps `dynamic: strict` from turning a rename into a runtime failure.

Integration tests use Testcontainers and exercise the real seams of each service:
listing snapshots → Kafka → index → search, event-fed replicas (quota after an
upgrade, seller names after a profile change), the internal endpoints refusing
user tokens, and the gateway's routing and header hygiene against stub
services.

The billing and placement suites go after the parts where being wrong costs money:
the free-plan quota gate, a signed webhook fulfilling an order exactly once, a
replayed webhook doing nothing, a forged signature granting nothing, and a booking
against an order that does not exist failing *as itself* rather than being
misreported as a lost slot. The double-booking test deliberately bypasses the
availability check and writes straight to the table — the guarantee lives in the
exclusion constraint, and a test that went through the friendly path would only
prove the friendly path is friendly.

```bash
python3 scripts/demo-billing.py    # 24 checks against a running stack
```

That script walks the whole monetisation story end to end — quota, upgrade,
takeover, sold-out inventory, webhook replay and forgery — against a live server.

They **skip** rather than fail when no Docker daemon is reachable, so `./mvnw test`
still works anywhere. That convenience has a sharp edge: a skipped suite still
reports `BUILD SUCCESS`. Set `NIVAS_REQUIRE_DOCKER=true` — as CI does — to turn a
missing daemon into a failure instead, so a misconfigured runner cannot go green
while testing nothing.

> **OrbStack / Colima users:** Testcontainers looks for `/var/run/docker.sock`,
> which neither creates. Without this the whole suite silently skips:
>
> ```bash
> export DOCKER_HOST="unix://$HOME/.orbstack/run/docker.sock"
> export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
> ```
>
> `scripts/env.sh` exports both if it detects OrbStack.

## Load testing

Measured on an M-series MacBook with the whole stack — Postgres, Redis,
Elasticsearch, Kafka and the API — running on the same machine, 36 listings
indexed. 50 virtual users, 12,093 requests over 4 minutes, **0 failures**.

| Endpoint | median | p95 | p99 | max |
| --- | --- | --- | --- | --- |
| Listing detail (cache-aside) | 2.5 ms | 7.2 ms | 18.9 ms | 45.7 ms |
| Geo radius + distance sort | 8.1 ms | 19.6 ms | 30.3 ms | 46.9 ms |
| Faceted search (6 aggregations) | 12.1 ms | 27.1 ms | 37.7 ms | 66.8 ms |
| Plain text search | 13.0 ms | 29.8 ms | 43.2 ms | 78.2 ms |

Two things worth reading off that table. Detail is roughly 4x faster than search
because it is usually served from Redis rather than Elasticsearch. And plain text
search is *slower* than faceted search — the filters narrow the candidate set
before scoring, while an unfiltered fuzzy `multi_match` plus `function_score` has
to score everything.

A caveat on the numbers: 36 listings fit comfortably in one shard and in page
cache, so these measure query construction and round trips, not retrieval at
scale. Treat them as a floor.

```bash
brew install k6
k6 run scripts/load-test.js                 # ramp to 50 VUs
PROFILE=stress k6 run scripts/load-test.js  # ramp to 300
```

Each virtual user presents a distinct `X-Forwarded-For`, as a real proxy would.
Without that, every VU shares one rate-limit bucket and roughly three quarters of
requests come back 429 — which costs a Redis call and never reaches
Elasticsearch, so the run reports a flattering p95 while measuring almost
nothing. The first version of this script did exactly that.

Seed first — against an empty index every query returns nothing and the numbers
mean nothing.

The script separates plain search, faceted search, geo search and listing detail
into their own metrics rather than reporting one aggregate. They have genuinely
different cost profiles: a faceted query runs six aggregations, while detail is
usually served from Redis. A single p95 across both would hide which one is slow.
Under the stress profile the rate limiter starts returning 429s — that is the
system working, so those are excluded from the failure rate.

## API

| Method | Path | Notes |
| --- | --- | --- |
| `POST` | `/api/v1/auth/register` | Returns an access + refresh pair |
| `POST` | `/api/v1/auth/login` | Constant-time against unknown emails |
| `POST` | `/api/v1/auth/refresh` | Rotates the refresh token |
| `POST` | `/api/v1/auth/logout-all` | Revokes every session |
| `GET` | `/api/v1/search` | Filters, facets, geo, sorting |
| `GET` | `/api/v1/properties/{id}` | Cached; records a de-duplicated view |
| `POST` | `/api/v1/properties` | Creates a draft |
| `PATCH` | `/api/v1/properties/{id}/status` | Submit / publish / sold / rented. Submitting or publishing an incomplete listing is a 400 `validation_failed` listing every missing field |
| `POST` | `/api/v1/properties/{id}/leads` | Anonymous, rate limited, idempotent |
| `GET` | `/api/v1/leads` | The owner's enquiry inbox |
| `GET` | `/api/v1/me/enquiries` | Enquiries the signed-in user has sent (listing, title, date) |
| `GET` | `/api/v1/saved-searches` | Stored filters, each with a new-match count |
| `POST` | `/api/v1/saved-searches` | Saves criteria; optional alerting |
| `GET` | `/api/v1/search/suggest` | Type-ahead: `suggestions` from the completion suggester, `places` (cities and localities, with live homes) from the places directory in memory |
| `GET` | `/api/v1/search/trending` | Today's most-viewed, from a Redis sorted set |
| `GET` | `/api/v1/properties/{id}/similar` | More-like-this, narrowed by price and distance |
| `GET` | `/api/v1/home` | The all-India home page, composed server-side |
| `GET` | `/api/v1/home/{city}` | A city's page; collapses to a takeover when one is sold |
| `GET` | `/api/v1/packages` | Catalogue; with `?city=` it reports real free slots |
| `POST` | `/api/v1/checkout` | Creates an order on the gateway. Grants nothing yet |
| `POST` | `/api/v1/payments/webhook` | Public, signature-verified, replay-proof |
| `GET` | `/api/v1/me/entitlements` | Current plan, quota used and remaining |
| `GET` | `/api/v1/analytics/overview` | Portfolio views, enquiries, conversion |
| `GET` | `/api/v1/analytics/listings/{id}` | One listing, with its price against the market |
| `POST` | `/api/v1/properties/{id}/refresh` | Moves a live listing back up; once a day |
| `POST` | `/api/v1/properties/{id}/repost` | Brings an expired listing straight back to live, details intact. Sellers get an in-app `listing.expiring` notice 3 days before expiry and `listing.expired` when it lapses |
| `GET` | `/api/v1/properties/{id}/quality` | Score out of 100 and the tips worth the most points |
| `PATCH` | `/api/v1/leads/{id}` | Lead status in the seller CRM |
| `POST` | `/api/v1/leads/{id}/notes` | Private notes on an enquiry |
| `PUT` | `/api/v1/leads/{id}/follow-up` | Schedule a follow-up; `GET /api/v1/leads/follow-ups` lists due ones |
| `GET` | `/api/v1/leads/export.csv` | Every enquiry, for the seller's own tools |
| `GET` | `/api/v1/orders/{id}/invoice` | GST invoice with a financial-year number |
| `GET` | `/api/v1/notifications` | The in-app inbox; `unread-count`, `read-all` |
| `POST` | `/api/v1/admin/index/rebuild` | Rebuilds the index from listing snapshots, then swaps the alias |
| `POST` | `/api/v1/admin/subscriptions/{id}/cancel` | Admin: ends a paid plan now (refund, abuse); the seller drops to the free tier |

A search combining most of it:

```bash
curl -G http://localhost:8080/api/v1/search \
  --data-urlencode "q=2 bhk koramangala" \
  --data-urlencode "listingType=RENT" \
  --data-urlencode "minPrice=20000" \
  --data-urlencode "maxPrice=60000" \
  --data-urlencode "bedrooms=2" \
  --data-urlencode "amenities=PARKING" \
  --data-urlencode "amenities=LIFT" \
  --data-urlencode "lat=12.9352" \
  --data-urlencode "lon=77.6245" \
  --data-urlencode "radiusKm=5" \
  --data-urlencode "sort=DISTANCE"
```

Returns results, per-dimension facet counts and price statistics in one round trip.

## Layout

```
nivas/
├── platform/
│   ├── nivas-contracts/      event envelope, topics, shared enums — nothing else
│   ├── nivas-commons/        errors, resource-server security, rate limiter, cache, HTTP clients
│   ├── nivas-messaging/      outbox, relay, inbox, dead-letter handling
│   └── nivas-test-support/   containers and test tokens
├── services/
│   ├── gateway/              routing, CORS, edge rate limit, request ids
│   ├── identity-service/     users, tokens, signing keys (JWKS)
│   ├── otp-service/          one-time codes
│   ├── listing-service/      listings and their lifecycle, localities, views
│   ├── search-service/       the index, search, home feed, trending, assistant
│   ├── lead-service/         enquiries and the seller CRM
│   ├── engagement-service/   shortlists, compare, saved searches, reviews
│   ├── monetization-service/ packages, orders, payments, invoices, placements
│   ├── analytics-service/    seller dashboards built from events
│   └── notification-service/ email, SMS, push and the in-app inbox
├── infra/                    docker-compose, Postgres init, Prometheus, Grafana
├── docs/adr/                 the decisions, and what they cost
└── scripts/
```

## Stack

Java 21 (virtual threads) · Spring Boot 4.2 · Spring Cloud Gateway · Spring Security 7 · Postgres 17 ·
Elasticsearch 9 · Redis 7 · Kafka (KRaft) · Flyway · Testcontainers ·
Micrometer + Prometheus + Grafana · springdoc OpenAPI

## Decisions

Each of these is written up in [`docs/adr/`](docs/adr/), including what it costs:

1. [Postgres as the system of record, Elasticsearch as a derived index](docs/adr/0001-postgres-as-source-of-truth.md)
2. [Transactional outbox instead of dual writes](docs/adr/0002-transactional-outbox.md)
3. [Stateless access tokens, stateful refresh tokens](docs/adr/0003-jwt-and-refresh-tokens.md)
4. [Redis for caching, rate limiting and counters](docs/adr/0004-redis-usage.md)
5. [Search relevance and the index mapping](docs/adr/0005-search-relevance.md)
6. [Promotion is slot inventory, enforced by an exclusion constraint](docs/adr/0006-placement-slots.md)
7. [Payments: a gateway port, and the webhook as the only source of truth](docs/adr/0007-payments-and-webhooks.md)
8. [Splitting the monolith into services](docs/adr/0008-microservices.md)
9. [Promoted placements: one service sells, one serves, one counts](docs/adr/0009-promoted-placement-serving-and-counting.md)
10. [Vendor adapters behind ports, off by default; photos through object storage](docs/adr/0010-vendor-adapters-and-media-storage.md)
