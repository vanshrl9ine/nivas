# 8. Splitting the monolith into services

**Status:** accepted — supersedes the "No microservices" line in
[`architecture.md`](../architecture.md) and the single-deployable assumption in
ADRs 0002 and 0003.

## Context

Nivas began as a modular monolith (`nivas-api`), and the package boundaries were
already drawn along domain lines. The goal now is to scale and deploy each domain
independently: search traffic is two orders of magnitude above listing writes,
payments need a smaller blast radius than browsing, and lead handling should keep
working when search is down.

A split only pays for itself if it does not turn into a **distributed monolith**.
That means services that read each other's tables, call each other synchronously
on every request, or must be deployed together. The rules below are written to
prevent exactly that.

## Decision

### The services

| Service | Owns | Store | Talks to |
| --- | --- | --- | --- |
| `gateway` | Routing, CORS, edge rate limits, request ids | Redis | every service (HTTP) |
| `identity-service` | Users, passwords, refresh tokens, **signing keys**, service clients | Postgres `identity`, Redis | `otp-service` (HTTP) |
| `otp-service` | One-time codes: issue, verify, quotas | Redis only | emits `notification.requested` |
| `listing-service` | Listings, localities, price history, entitlement replica | Postgres `listing`, Redis | emits `listing.changed`, `listing.viewed` |
| `search-service` | The Elasticsearch index, search, suggest, trending, similar, home feed, assistant | Elasticsearch, Redis | consumes `listing.*`; calls `monetization` for placements |
| `lead-service` | Enquiries, seller CRM (status, notes, follow-ups), response time | Postgres `lead`, Redis | consumes `listing.changed`; emits `lead.*` |
| `engagement-service` | Shortlists, recently viewed, saved searches + alerts, locality reviews | Postgres `engagement` | calls `search`, `listing`; emits `notification.requested` |
| `monetization-service` | Packages, orders, payments, webhooks, subscriptions, entitlements, placements | Postgres `monetization` | consumes `listing.changed`; emits `billing.*` |
| `analytics-service` | Seller dashboards, market comparison | Postgres `analytics` | consumes `listing.*`, `lead.*` |
| `notification-service` | Delivery (email/SMS/in-app), templates, delivery log, seller inbox | Postgres `notification` | consumes `notification.requested`, `lead.*`, `billing.*` |

Each service is its own Spring Boot application with its own database (one
Postgres *server* in development, one *database per service*, no shared tables),
its own Flyway history starting at `V1`, and its own Docker image.

### Rule 1 — data is owned, never shared

A service reads only its own tables. When it needs another service's data it
either keeps a **local replica fed by events** (preferred), or makes an HTTP call
with a timeout, a circuit breaker and a fallback.

Replicas are deliberately narrow. `lead-service` needs to know who owns a
listing, so it stores `listing_ref(id, owner_id, title, city, status)`, not the
listing.

### Rule 2 — events carry state, and are versioned

Every topic is named `nivas.<domain>.v<N>` and carries an `EventEnvelope`
(`eventId`, `type`, `aggregateId`, `aggregateVersion`, `occurredAt`, `producer`,
`payload`). `listing.changed` carries the **full listing snapshot**, taken *after*
the flush so its version is the committed row version.

The monolith's indexer deliberately carried only an id and re-read Postgres,
because a stale payload could otherwise reinstate old data. That protection is
kept, but moved: the snapshot carries the row version, and Elasticsearch's
**external versioning** rejects anything older than what it already holds. The
index converges on the newest write whatever order events arrive in. This is
what lets `search-service` exist without a connection to the listing database.

Rejected alternative, *notify-then-fetch*: publish ids only and have each
consumer call `GET /internal/listings/{id}`. It is simpler to reason about, but
it turns every listing change into N synchronous calls back into the producer,
and makes every consumer fail when the producer is down. Pull is kept only for
the one case that needs it: a full index rebuild pages through
`GET /internal/listings/snapshots`.

### Rule 3 — the outbox is everywhere, and so is the inbox

Every service that publishes uses the transactional outbox from ADR 0002, now a
shared library (`platform/nivas-outbox`). Every consumer that writes to Postgres
records the `eventId` in `inbox_events` **in the same transaction** as its
writes, so redelivery is a no-op rather than a double count. Consumers without a
database (search) are idempotent by construction (external versions, `ZADD`).

Failed messages are retried with backoff and then parked on `<topic>.DLT`, never
dropped silently and never acknowledged by a catch-all.

### Rule 4 — tokens are verified by every service, not trusted from headers

`identity-service` signs tokens with **RS256** and publishes the public keys at
`/.well-known/jwks.json` with a stable `kid`. Every service validates tokens
itself as an OAuth2 resource server. The gateway forwards the bearer token
unchanged; it never translates it into an `X-User-Id` header a downstream
service would have to trust.

Service-to-service calls use the same mechanism: `identity-service` issues
short-lived `client_credentials` tokens with `scope=internal`, and every
`/internal/**` endpoint requires that scope. Nothing is trusted because of the
network it came from.

Rejected: a shared HMAC secret (as before). Every service holding the signing
key means every service can mint a token for any user.

### Rule 5 — OTP is a separate service and only verifies

`otp-service` issues and checks codes and nothing else; identity decides what a
verified phone means (sign in, link a number). Codes come from `SecureRandom`,
are stored **hashed** with a per-code salt, expire after 10 minutes, allow 5
attempts, and are bound by a 30-second resend cooldown plus hourly and daily
quotas. All counters are single Lua scripts, so two concurrent requests cannot
both slip under a limit.

### Rule 6 — synchronous calls degrade

Every HTTP client has a connect timeout, a read timeout and a circuit breaker.
Optional enrichment (placements on the home feed, the placements panel in
seller analytics) falls back to empty rather than failing the page.

### Shared code is small on purpose

`platform/` holds three libraries: `nivas-contracts` (event and enum types,
nothing else), `nivas-commons` (error format, security config, rate limiter,
HTTP client conventions) and `nivas-outbox`. They are built in the same
reactor, so a contract change breaks the build of every consumer immediately
instead of at runtime.

## What it costs

- **Eventual consistency between services.** After a purchase, the new listing
  quota reaches `listing-service` through an event, usually within a second.
  The checkout success page shows the entitlement from `monetization-service`
  itself, so the seller does not see the lag.
- **Ten deployables instead of one.** Local development needs
  `docker compose up`, and the integration tests need Docker.
- **Joins across domains are gone.** Seller analytics used to join listings,
  leads and views in one query. It now keeps its own tables built from events,
  which is more code and costs storage, and is the reason it can answer
  dashboard queries without touching the transactional databases.
- **One transaction no longer spans domains.** Checkout used to book placements
  and grant entitlements in one transaction. Both now live in
  `monetization-service` for exactly that reason: the boundary was drawn
  around the transaction, not around a noun.

## Migrating existing data

Nivas has no production data yet, so each service starts from a fresh `V1`
baseline. With data, the path would be: stop writes, `pg_dump --table` the
tables each service owns into its database, publish a snapshot of every listing
to `nivas.listing.v1` to seed the replicas, and rebuild the index.
