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

| Service | Port | Owns | Store | Publishes | Consumes / calls |
| --- | --- | --- | --- | --- | --- |
| `gateway` | 8080 | Routing, CORS, edge rate limit, request ids | Redis | — | every service (HTTP) |
| `identity-service` | 8081 | Users, passwords, refresh tokens, **signing keys**, service clients | Postgres `identity`, Redis | `nivas.user.v1` | calls `otp-service` |
| `listing-service` | 8082 | Listings and their lifecycle (publish, refresh, expire, close, repost), localities, price history, quality score, seller profile and entitlement replicas | Postgres `listing`, Redis | `nivas.listing.v1`, `nivas.listing-views.v1`, `nivas.notification.v1` | `user`, `billing` |
| `search-service` | 8083 | The Elasticsearch index, search, suggest, trending, similar, home feed, assistant | Elasticsearch, Redis | — | `listing`, `listing-views`; calls `listing` (rebuild, localities) and `monetization` (placements) |
| `lead-service` | 8084 | Enquiries, seller CRM (status, notes, follow-ups, CSV export), response time | Postgres `lead`, Redis | `nivas.lead.v1`, `nivas.notification.v1` | `listing` |
| `engagement-service` | 8085 | Shortlists, compare, recently viewed, saved searches and alerts, locality reviews | Postgres `engagement`, Redis | `nivas.notification.v1` | `listing`, `listing-views`, `user`; calls `search` (`POST /internal/search`) |
| `monetization-service` | 8086 | Packages, coupons, orders, payments, webhooks, invoices, subscriptions, entitlements, placements | Postgres `monetization` | `nivas.billing.v1`, `nivas.notification.v1` | `listing` |
| `analytics-service` | 8087 | Seller dashboards, funnel, response time, price position and estimate | Postgres `analytics` | — | `listing`, `listing-views`, `lead` |
| `notification-service` | 8088 | Delivery (email, SMS, push, in-app), templates, retries, delivery log, seller inbox | Postgres `notification` | — | `notification`, `user` |
| `otp-service` | 8089 | One-time codes: issue, verify, quotas | Redis only | `nivas.notification.v1` | — |

Producers that want a message delivered publish a `NotificationRequested` on
`nivas.notification.v1` with a `dedupeKey`; they do not know how it is delivered.
Only `notification-service` owns channels and contact details (kept current from
`nivas.user.v1`).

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
shared library (`platform/nivas-messaging`). Every consumer that writes to Postgres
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

`platform/` holds three runtime libraries: `nivas-contracts` (event and enum
types, nothing else), `nivas-commons` (error format, resource-server security,
rate limiter, Redis cache, HTTP clients with circuit breakers, OpenAPI) and
`nivas-messaging` (outbox, relay, inbox, dead-letter handling), plus
`nivas-test-support` for tests (containers, test tokens). They are built in the same
reactor, so a contract change breaks the build of every consumer immediately
instead of at runtime.

### The gateway routes; it does not authenticate

The gateway is Spring Cloud Gateway (server WebMVC, so it runs on virtual
threads like everything else). It owns the concerns that belong at the edge and
nowhere else:

- `/internal/**`, `/oauth2/**` and other services' `/actuator/**` return 404
  from outside, so the internal surface is not reachable even by mistake.
- Client-supplied `X-Forwarded-For`, `Forwarded`, `X-Real-IP` and
  `X-Forwarded-Host/Proto/Port` are replaced or stripped, so per-IP limits and
  anonymous viewer keys downstream cannot be spoofed.
- Every request gets an `X-Request-Id` (kept if well-formed), and a coarse
  per-IP limit runs in Redis; it fails open, because the services keep their
  own finer limits.
- CORS is answered once at the edge, and `Origin` is removed before proxying.

It does not validate tokens: that is Rule 4.

### The search index is rebuilt without downtime

The index is a pure projection, so it is rebuilt rather than migrated:
`properties` is an **alias** over a concrete `properties_<timestamp>` index. A
rebuild creates a new index, sets a short-lived Redis marker so live updates
are written to both indices, pages every listing snapshot from
`listing-service`, swaps the alias atomically, then clears the marker. A listing
that stops being live is kept as a **tombstone** (status, no suggestion) rather
than deleted, because a delete has no version and a late, older snapshot could
otherwise bring it back. Every query filters on `status = ACTIVE`; tombstones
are purged after seven days.

### Platform version

All services build on Spring Boot 4.2 and the Spring Cloud 2026.0 release train
(the first that supports Boot 4.2; the gateway needs it). One parent POM pins
both, so services cannot drift apart.

## What it costs

- **Eventual consistency between services.** After a purchase, the new listing
  quota reaches `listing-service` through an event, usually within a second.
  The checkout success page shows the entitlement from `monetization-service`
  itself, so the seller does not see the lag.
  `listing-service` asks `monetization-service` before it refuses a publish as
  over the limit, so a seller who publishes within that second is not refused.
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

- **Every consumer orders by a version, which the producer must supply.**
  Listing events carry the row version. An entitlement is not one row (it is
  whichever subscription is current), so monetization keeps a per-seller
  counter bumped in the same transaction. Lead events are keyed by listing for
  partitioning, so the lead's own row version travels in the payload.
  Timestamps are only a fallback for events that predate versions.

## Migrating existing data

Nivas has no production data yet, so each service starts from a fresh `V1`
baseline. With data, the path would be: stop writes, `pg_dump --table` the
tables each service owns into its database, publish a snapshot of every listing
to `nivas.listing.v1` to seed the replicas, and rebuild the index.
