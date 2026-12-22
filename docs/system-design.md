# Nivas — system design, explained from first principles

This document exists so you can answer *any* question about this system truthfully.
It is written as a teaching document, not a reference manual: every section states
the **problem** first, then the **obvious solution**, then **why the obvious
solution breaks**, and only then what this system does and what that cost.

If you can reproduce the reasoning in §6, §9 and §13 on a whiteboard without
notes, you can hold a design conversation about this project with anyone.

> **On honesty.** Learn this properly and you never have to be evasive. If an
> interviewer asks how much you wrote versus how much was AI-assisted, the strong
> answer is the true one — everybody is building with AI now, and what they are
> really testing is whether you understand the decisions and can defend the
> trade-offs. A candidate who says "I used AI heavily, and here is why we chose an
> outbox over dual writes, and here is what it costs us" is *more* convincing than
> one who claims to have hand-typed everything and then stumbles on why the
> indexer uses external versioning.

---

## Contents

| § | Section | Read it when |
| --- | --- | --- |
| 1 | [How to use this document](#1-how-to-use-this-document) | First |
| 2 | [The 60-second version](#2-the-60-second-version) | Memorise this |
| 3 | [What the system does](#3-what-the-system-does) | Framing |
| 4 | [Requirements and scale assumptions](#4-requirements-and-scale-assumptions) | Framing |
| 5 | [The architecture, in one picture](#5-the-architecture-in-one-picture) | Draw this from memory |
| 6 | [The central decision: two stores, one truth](#6-the-central-decision-two-stores-one-truth) | **Most important** |
| 7 | [The write path, step by step](#7-the-write-path-step-by-step) | Core |
| 8 | [The read path, step by step](#8-the-read-path-step-by-step) | Core |
| 9 | [Deep dive: the transactional outbox](#9-deep-dive-the-transactional-outbox) | **Most asked about** |
| 10 | [Deep dive: search is the mapping](#10-deep-dive-search-is-the-mapping) | Core |
| 11 | [Deep dive: Redis, three different ways](#11-deep-dive-redis-three-different-ways) | Core |
| 12 | [Deep dive: authentication](#12-deep-dive-authentication) | Common |
| 13 | [Deep dive: selling position as inventory](#13-deep-dive-selling-position-as-inventory) | **Most distinctive** |
| 14 | [Deep dive: payments and webhooks](#14-deep-dive-payments-and-webhooks) | Core |
| 15 | [Deep dive: seller analytics](#15-deep-dive-seller-analytics) | Supporting |
| 16 | [The numbers](#16-the-numbers) | Memorise the table |
| 17 | [Where this breaks](#17-where-this-breaks) | Senior-level signal |
| 18 | [Known limitations](#18-known-limitations) | **Credibility** |
| 19 | [Interview question bank](#19-interview-question-bank) | Practice |
| 20 | [A study plan](#20-a-study-plan) | Last |

---

## 1. How to use this document

Read it in three passes.

**Pass one (1 hour).** Read §2–§8. Do not read the deep dives. Your goal is to be
able to draw the diagram in §5 and narrate what happens when someone publishes a
listing. Stop there.

**Pass two (3–4 hours, spread over days).** Read one deep dive per sitting, and
after each one open the actual file it describes and read the code. The file
paths are given. Reading the code *after* the explanation is much more effective
than before, because you already know what to look for.

**Pass three (ongoing).** Work through §19 out loud. Not in your head — out loud,
or written down. The gap between "I understand this" and "I can explain this
under mild pressure" is entirely closed by rehearsal, and there is no shortcut.

A rule that will serve you well: **for every design decision, know the cost.**
Interviewers do not probe what you built, they probe whether you understand what
you gave up. Every section below ends with a cost for exactly this reason.

---

## 2. The 60-second version

This is the answer to "tell me about a project you're proud of". Practise it
until it is boring to you.

> Nivas is a property search platform — think a small Housing.com. The
> interesting part is not the CRUD, it's that it has two data stores that must
> never disagree.
>
> Postgres is the system of record: listings, users, orders. Elasticsearch serves
> search, because you cannot do faceted geo search with relevance ranking in
> Postgres at any reasonable speed. But that means the same listing lives in two
> places, and the classic bug is that you write to Postgres, then write to
> Elasticsearch, the second call fails, and now a listing exists but is
> unfindable — and nothing ever notices.
>
> So I used a transactional outbox. The listing row and an event row commit in
> the same database transaction — that's the whole trick, it's atomic because
> it's one transaction in one database. A relay polls the outbox with `FOR UPDATE
> SKIP LOCKED`, publishes to Kafka, and an indexer projects into Elasticsearch
> using the row's version as an external document version, so a redelivered or
> out-of-order event gets rejected by Elasticsearch instead of overwriting newer
> data.
>
> On top of that there's a monetisation layer I'm more proud of, actually.
> Sellers buy promotion — position on a city home page. Instead of a `promoted`
> boolean, I modelled position as finite inventory: a slot, in a city, for a date
> range. A Postgres GIST exclusion constraint makes double-booking literally
> unrepresentable. Which means "exclusive takeover of a city's home page" needs
> no special code at all — it's just buying every slot.

Then stop talking. Let them pick which thread to pull.

---

## 3. What the system does

A two-sided marketplace.

**Buyers/tenants** search listings with filters (price, bedrooms, type, amenities,
furnishing), facets (counts per filter value, returned with the results), geo
search ("within 5 km of here, nearest first"), full-text relevance, type-ahead
autocomplete, "similar homes", and saved searches that email them new matches.

**Sellers/agents** create listings, publish them, receive enquiries, and see
analytics — views, enquiries, conversion, and how their price compares to the
market.

**The business** sells listing quota (one listing free, packs beyond that) and
promotion (position on search results or a city home page, up to an exclusive
takeover of a whole city's home page).

That third bullet is what makes it a *product* rather than a CRUD exercise, and
it is where the most interesting engineering is.

---

## 4. Requirements and scale assumptions

State assumptions explicitly in an interview. It signals you know that "design a
property portal" is meaningless without numbers.

### Functional

- Search must return results **and** facet counts in one round trip.
- A published listing must become searchable **without operator intervention**,
  and must never be lost silently.
- A seller's plan limits how many listings can be **live at once**.
- Promotion sold for a city and period must be **exclusive** where sold as such.
- Payment must grant entitlements **exactly once**.

### Non-functional (the assumed target)

| Dimension | Assumption | Why it matters here |
| --- | --- | --- |
| Catalogue size | ~1M active listings | Fits comfortably in one ES index; no sharding design needed |
| Read:write ratio | ~1000:1 | Justifies a derived read store and aggressive caching |
| Search latency | p95 < 200 ms | Drives "filters must not score", and facets in one query |
| Indexing lag | seconds, not minutes | Acceptable: a listing appearing 3 s later is fine; *silently never* is not |
| Consistency | **Eventual** for search, **strong** for money | The single most important sentence in this document |

That last row is the design in one line. Search being a few seconds stale is
invisible to users. Selling the same home page slot twice is a refund, an angry
customer, and a bug you cannot paper over. So they get different guarantees, on
purpose.

---

## 5. The architecture, in one picture

Learn to draw this. Left to right, five boxes on top, the pipeline underneath.
Each box labelled "API" is now several services, each with its own database
(see [ADR 0008](adr/0008-microservices.md)), but the write path for a listing
still has exactly this shape: `listing-service` writes the row and the outbox
row together, and `search-service` consumes.

```mermaid
flowchart LR
    WEB["Next.js<br/><i>nivas-web</i>"] -->|REST + JWT| API["Spring Boot API"]

    API -->|"listing + outbox row<br/><b>ONE transaction</b>"| PG[("Postgres 17<br/><b>system of record</b>")]
    API -->|"search / facets / geo"| ES[("Elasticsearch 9<br/><i>derived index</i>")]
    API -.->|"cache · rate limit · counters"| RD[("Redis 7")]

    PG -->|"poll FOR UPDATE SKIP LOCKED"| RELAY["Outbox relay<br/><i>@Scheduled, 1 s</i>"]
    RELAY --> KFK{{"Kafka<br/><i>key = listing id</i>"}}
    KFK -->|"listing snapshot"| IDX["Indexer<br/><i>search-service</i>"]
    IDX -->|"upsert, EXTERNAL_GTE version"| ES

    classDef truth fill:#e8f0fe,stroke:#4285f4,color:#1a1a1a
    classDef derived fill:#fef7e0,stroke:#f9ab00,color:#1a1a1a
    classDef pipe fill:#f1f3f4,stroke:#5f6368,color:#1a1a1a
    class PG truth
    class ES derived
    class RELAY,KFK,IDX pipe
```

**The one thing to internalise:** the arrow from API to Elasticsearch is
**read-only**. The API never writes to Elasticsearch on the request path. Every
write reaches the index through the pipeline at the bottom. If you remember
nothing else from this document, remember that.

---

## 6. The central decision: two stores, one truth

### The problem

You need faceted search with geo filtering and relevance ranking. Postgres can
technically do full-text search (`tsvector`) and geo (`PostGIS`), but it cannot
give you "here are 20 results ranked by relevance, plus counts for every filter
value, plus a price histogram" in one query at low latency. Elasticsearch is
built for exactly that.

So you need both. The moment you have both, you have a **consistency problem**.

### The obvious solution — and why it fails

```java
// The bug that this entire architecture exists to prevent.
propertyRepository.save(property);      // Postgres: committed
elasticsearchClient.index(document);    // network call — what if this throws?
```

This is a **dual write**. Two systems, two independent failure domains, no
atomicity between them. Failure modes:

1. **Second write fails.** Listing exists, is not searchable. Nobody notices —
   there is no error on any subsequent request. The seller sees their listing in
   their dashboard and assumes it is live. It is not.
2. **Process dies between the two.** Same outcome.
3. **Two concurrent updates race.** Update A commits to Postgres first, but its
   ES write lands *second*. Elasticsearch now holds the older document forever.
4. **You wrap it in a transaction.** Does not help — the database transaction
   cannot roll back a network call that already reached Elasticsearch.

The insidious part is #1: **the system does not know it is broken.** There is no
alert, no exception, no failing health check. You find out from a support ticket
weeks later.

### What this system does

Make the two writes *one* write, to *one* system, and derive the rest.

Postgres is the **system of record**. Elasticsearch is a **derived index** — a
cache with a query language. This gives one enormous property:

> **Elasticsearch can be deleted at any time and rebuilt from Postgres.**

There is an endpoint that does exactly that (`POST /api/v1/admin/index/rebuild`).
That is not a convenience feature — it is the proof that the design is sound. If
you cannot rebuild your derived store from your source of truth, it is not
derived, it is a second source of truth, and you have two systems that can
disagree permanently.

### What it costs

- **Eventual consistency on search.** A listing published now is searchable in
  ~1–3 seconds, not instantly. The UI is built to expect that.
- **More moving parts.** A relay and a Kafka consumer are two more things that
  can break, need monitoring, and need to be understood by whoever is on call.
- **Debugging spans systems.** "Why is this listing not showing up" now has four
  possible answers instead of one, which is why the outbox has a backlog gauge
  and the indexer has counters.

> **Interviewer will ask:** *"Why not just use Postgres full-text search and skip
> Elasticsearch entirely?"*
>
> Good answer: "For this catalogue size, honestly, you could get quite far. I'd
> reach for Elasticsearch when I need facet counts on every query — that's the
> thing Postgres makes you pay for with a separate aggregate query per facet
> dimension — plus geo-distance sorting and real relevance tuning like synonyms
> and per-field boosts. If the product were just filtering with no facets and no
> relevance, I'd have kept it in Postgres and avoided this entire pipeline. The
> pipeline is the cost of the query capability."

That answer is strong because it concedes the point where the point is
conceivable. Never defend a decision as unconditionally correct.

---

## 7. The write path, step by step

What happens when a seller publishes a listing.

```mermaid
sequenceDiagram
    autonumber
    participant S as Seller
    participant API as Spring Boot API
    participant PG as Postgres
    participant R as Outbox relay
    participant K as Kafka
    participant I as Indexer
    participant ES as Elasticsearch

    S->>API: PATCH /properties/{id}/status ACTIVE
    API->>API: check plan quota (BillingService)
    rect rgb(232, 240, 254)
    Note over API,PG: ONE transaction — this is the whole trick
    API->>PG: UPDATE properties SET status='ACTIVE', version=version+1
    API->>PG: INSERT INTO outbox_events (aggregate_id, payload)
    API->>PG: COMMIT
    end
    API-->>S: 200 OK — listing is live, index will catch up

    loop every 1 s
        R->>PG: SELECT ... WHERE status='PENDING'<br/>FOR UPDATE SKIP LOCKED LIMIT 100
        R->>K: send(key = listing id, payload)
        R->>PG: mark PUBLISHED
    end

    K->>I: deliver event (full snapshot, version = committed row version)
    I->>ES: index(document, version = snapshot.version, EXTERNAL_GTE)
    I->>K: acknowledge offset
```

Walk through the four non-obvious steps.

**Step 2 — the quota check.** Publishing is gated by the seller's plan. Note it
gates the *transition into* `ACTIVE`, and the quota counts listings that are
currently live, not listings ever created. So archiving one frees capacity. This
matters: `countByOwnerIdAndStatus(ownerId, ACTIVE)` is the quota query, and if
you'd instead counted all rows the free plan would mean "one listing, ever",
which is a different and worse product.

**Steps 4–6 — the atomic bit.** The listing update and the outbox insert are in
the same transaction against the same database. There is no distributed
transaction, no two-phase commit, no XA. Either both rows are there or neither
is. This is the entire reason the pattern works, and it is why the outbox table
must live in the *same database* as the data it describes.

**Step 9 — `FOR UPDATE SKIP LOCKED`.** Multiple API instances all run the relay.
Without `SKIP LOCKED`, instance B blocks waiting for instance A's rows. With it,
B skips locked rows and takes different ones. This is what makes the relay safe
to run on every node with no leader election, no distributed lock, no ZooKeeper.

**Step 12 — index the snapshot, guarded by its version.** The event carries the
whole listing, taken *after* the flush so it holds the committed row version.
The indexer in `search-service` has no connection to the listing database; it
writes the snapshot with `version_type=external_gte`. If events arrive late or
out of order, Elasticsearch rejects any snapshot older than the one it already
holds, so the index converges on the newest write.

The monolith did this differently: it indexed nothing from the event and
re-read the row from Postgres. That was the right call when the indexer and the
listing table shared a process, and it stopped being right when search became
its own service: re-reading would mean a synchronous call into
`listing-service` for every event, and search would fail whenever listing did.
Versioned snapshots give the same guarantee without the coupling.

> **Interviewer will ask:** *"Isn't indexing the payload dangerous? It could be
> stale."*
>
> "It would be if the payload were a notification. Here it's a snapshot with
> the version Postgres committed, and the index only accepts a version at least
> as new as what it holds. A stale snapshot is rejected, not applied. The one
> case that needs extra care is removal: a delete has no version, so a listing
> that stops being live is kept as a tombstone with its status, filtered out of
> every query, and purged a week later."

---

## 8. The read path, step by step

Two different reads, deliberately different.

### Search — never touches Postgres

```mermaid
sequenceDiagram
    autonumber
    participant U as Buyer
    participant API as API
    participant RD as Redis
    participant ES as Elasticsearch

    U->>API: GET /search?q=2 bhk koramangala&maxPrice=60000&lat=..&lon=..
    API->>RD: rate limit check (Lua, atomic)
    RD-->>API: allowed, 59 remaining
    API->>API: build query — free text in must, filters in filter
    API->>ES: one request: query + aggregations
    ES-->>API: hits + facet counts + price stats
    API-->>U: results, facets, stats — one round trip
```

Search is served entirely from Elasticsearch. No Postgres call. The facets come
back in the same request as the results, because they are aggregations on the
same query — that is the thing Elasticsearch is genuinely good at and the reason
it is in the stack.

### Detail — cache-aside on Postgres

```mermaid
sequenceDiagram
    autonumber
    participant U as Buyer
    participant API as API
    participant RD as Redis
    participant PG as Postgres

    U->>API: GET /properties/{id}
    API->>RD: GET property-detail::{id}
    alt cache hit
        RD-->>API: cached DTO
    else miss
        API->>PG: SELECT with entity graph
        API->>RD: SET with 10m TTL
    end
    API->>RD: record view (dedup per viewer, 30m)
    API-->>U: 200 detail
```

The detail page reads from **Postgres**, not Elasticsearch. Deliberate: the
detail page should show current truth, and it is the page a seller checks right
after editing. Search can lag; the detail page should not.

> **Interviewer will ask:** *"Why is search served from ES but detail from
> Postgres? Isn't that inconsistent?"*
>
> "It's a deliberate split by consistency requirement. Search is a discovery
> surface — a few seconds of staleness is invisible. The detail page is where a
> seller verifies their own edit landed, so staleness there is a support ticket.
> The index also only stores the fields search needs, so the detail page would
> need Postgres for the rest anyway."

---

## 9. Deep dive: the transactional outbox

**Code:** `outbox/OutboxRelay.java`, `outbox/OutboxEventRepository.java`,
`indexing/PropertyIndexer.java`

This is the pattern you will be asked about most. Know it cold.

### The state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING: written in the business transaction
    PENDING --> PUBLISHED: relay sent to Kafka, marked OK
    PENDING --> PENDING: send failed, attempts++
    PENDING --> FAILED: attempts reached 5
    PUBLISHED --> [*]: deleted after 7 days
    FAILED --> [*]: deleted after 24 months
```

### Delivery guarantee: at-least-once, not exactly-once

The relay publishes to Kafka, then marks the row `PUBLISHED`. If it crashes
between those two, the event is republished on the next tick. **Exactly-once does
not exist here** and pretending otherwise is the wrong answer.

So the consumer must be **idempotent**. Two mechanisms make it so:

1. The event is a full snapshot, so processing it twice produces the same
   document.
2. Elasticsearch external versioning rejects the stale one (below).

### External versioning — the part people miss

```java
@Document(indexName = "properties",
          versionType = Document.VersionType.EXTERNAL_GTE,
          storeVersionInSource = false)
```

Every listing row has a JPA `@Version` optimistic-lock column. That number is
passed to Elasticsearch as the **external document version**. Elasticsearch then
enforces: *reject any write whose version is lower than what I already hold.*

Concretely: updates v5 and v6 happen quickly; their events are processed out of
order, v6 first. The v5 write arrives second and Elasticsearch **rejects it**.
The index keeps v6. Without this, the index would silently hold v5 — the older
data — forever.

`EXTERNAL_GTE` rather than `EXTERNAL` because at-least-once delivery means the
*same* version legitimately arrives twice, and that must be allowed, not an
error.

### Why the publish happens inside the claiming transaction

Look closely at `OutboxRelay.drain()`: it is `@Transactional`, and the Kafka send
happens while the claiming transaction still holds its row locks. That is
deliberate. If the transaction committed first and *then* published, a second
instance could claim the same rows in the gap and publish them twice.

It has a real cost: a slow Kafka broker holds database row locks. That is why the
batch is capped at 100 and the send has a hard 10-second timeout. This is a
genuine trade-off worth naming out loud — it is exactly the kind of detail that
distinguishes someone who read about the pattern from someone who implemented it.

### Failure handling in the consumer

Two failure classes, handled differently:

| Failure | Action | Why |
| --- | --- | --- |
| Malformed JSON | log, **acknowledge**, drop | Retrying cannot help; not acking blocks the partition forever |
| ES or PG unavailable | **do not acknowledge**, throw | Must be redelivered once they recover |

That distinction — poison message versus transient outage — is what stops one bad
event from wedging the pipeline.

### Ordering

Kafka messages are keyed by listing id, so all events for one listing land on one
partition and are processed in order. Ordering *across* listings is not preserved
and does not need to be.

### What it costs

- At-least-once means every consumer must be idempotent, forever.
- Extra latency (poll interval + Kafka + projection).
- The outbox table needs housekeeping — published rows are deleted after 7 days,
  rows parked as FAILED after 24 months.
- More operational surface: the backlog gauge exists because a stuck relay is
  otherwise invisible.

> **Interviewer will ask:** *"Why Kafka? The relay could write to Elasticsearch
> directly."*
>
> "It could, and for this scale that would be simpler and I'd probably defend it.
> Kafka buys three things: the indexer scales and fails independently of the
> relay; other consumers can be added later without touching the write path — the
> saved-search alerting is a natural second consumer; and there's a replayable log
> when the index needs rebuilding. If I were optimising for fewest moving parts
> I'd drop it. I kept it because the fan-out to more consumers is the realistic
> next requirement."
>
> Conceding "you're right, this is more than strictly needed" is a *strength*.

---

## 10. Deep dive: search is the mapping

**Code:** `resources/elasticsearch/property-mapping.json`,
`search/PropertyQueryBuilder.java`, `search/document/PropertyDocument.java`

The lesson: **search quality lives in the index mapping, not in the query.** Most
people try to fix bad results by making the query cleverer. It is almost always
the analysis chain.

### `dynamic: strict`

The mapping is authored by hand as JSON and set to `dynamic: strict`. A field the
mapping does not know about causes the write to **fail** rather than being
indexed with a guessed type.

This caught a real bug during development. The index was being auto-created by
Elasticsearch from the first document, which meant the hand-written mapping was
never applied: `location` was inferred as two floats instead of a `geo_point`
(so every geo query was silently broken), and the completion suggester did not
exist. Search still *appeared* to work. Now `SearchIndexInitializer` creates the
index at startup, and there is a test asserting the mapping is the authored one —
because the failure mode was "works, but wrongly", which is the worst kind.

### The analysis chain

| Field | Index analyzer | Search analyzer | Why they differ |
| --- | --- | --- | --- |
| `title` | `nivas_text` | `nivas_text_search` | Synonyms applied at **search** time only |
| `title.autocomplete` | `nivas_autocomplete_index` (edge-ngram) | `nivas_autocomplete_search` | Ngram the index, **not** the query |
| `suggest` | completion type | — | With a **city context** |

Two things here are the classic mistakes:

**Edge-ngrams belong on the index side only.** Indexing "koramangala" produces
`k`, `ko`, `kor`, …. If you also ngram the *query*, then searching "kor" produces
`k`, `ko`, `kor` and you match far too much. Index-side ngrams + plain search
analyzer is the correct pairing.

**Synonyms belong at search time.** Applying them at index time bakes them in —
changing the synonym list then means reindexing everything. At search time,
editing the list takes effect immediately.

### Type-ahead places come from memory, not the index

`GET /api/v1/search/suggest` answers two lists. `suggestions` are phrasings of
live listings from the completion suggester. `places` are at most six cities and
localities, matched in memory against the places directory (`PlaceSuggester`), so
a keystroke costs no extra query and places still answer while Elasticsearch is
down.

- **Match:** the start of the name, or of any word in it, or of a city alias
  (`bangalore`), blind to case and accents. From 4 characters, one wrong,
  missing, extra or swapped letter is forgiven.
- **Order:** the places of the city being searched, then exact, prefix, word
  start, typo; then more live homes; then name.
- **"2 bhk in kora":** when the whole text names no place, leading words are
  dropped one at a time until the rest does. An ending needs 3 characters, and 6
  before a typo in it is forgiven: "sale" is one letter from Saket.
- **Counts** (`listings`) are one terms aggregation cached for 10 minutes. They
  are null when Elasticsearch could not answer.

`city` takes a slug, a name or an alias, for both lists. An unknown city is not
an error.

### Filters must never score

```java
// Free text — scored, affects ranking
bool.must(match(title, query));
// Everything else — unscored, cacheable
bool.filter(term(city, ...), range(price, ...), geoDistance(...));
```

An exact price match is not "more relevant". Putting price into `must` means
Lucene computes a score contribution for it, which is meaningless, and — more
practically — filter clauses are cached by Elasticsearch and `must` clauses are
not. There is a unit test that serialises the generated query to JSON and asserts
filters have not drifted into the scoring clause, because this is the exact bug
that creeps back in during a refactor.

### `scaled_float` for money

`price` is `scaled_float` with `scaling_factor: 100`. It stores rupees as an
integer number of paise internally. Floating-point money is a bug generator; this
gives exact two-decimal behaviour with integer storage.

### What it costs

- The mapping is a migration-shaped artifact: changing an analyzer means a
  reindex, which is why the rebuild endpoint exists.
- `dynamic: strict` means adding a field to the document class without adding it
  to the mapping fails at runtime. There is a reflection test that walks
  `PropertyDocument` and asserts every field exists in the mapping, so this fails
  in CI instead.

---

## 11. Deep dive: Redis, three different ways

**Code:** `config/RedisConfig.java`, `common/ratelimit/RateLimiter.java`,
`resources/redis/sliding-window-rate-limit.lua`, `analytics/ViewCounterService.java`

Redis is used for three unrelated jobs. Be able to name all three and say why
each one is *not* Postgres.

### (a) Cache-aside on listing detail

TTLs are per-cache, not global: detail 10 min, search results 60 s, type-ahead
place counts 10 min, locality reference data 6 h. One global TTL is always wrong for something.

Two details worth knowing:

- **Nulls are never cached.** Caching a 404 pins it for the whole TTL for a
  listing that is about to be published.
- **The cache manager is transaction-aware**, so eviction happens *after* commit.
  Evicting before commit opens a window where a concurrent read repopulates the
  cache from pre-commit state — and now the cache is wrong until the TTL expires.

### (b) Distributed rate limiting — a sliding window in Lua

The naive counter (`INCR key`, expire after a minute) is a **fixed window**, and
it allows a burst of *twice* the limit across a boundary: 60 requests at 11:59:59
and 60 more at 12:00:01 is 120 requests in two seconds, with a limit of 60/min.

This uses a sorted set where each request is a member scored by its timestamp:

```lua
redis.call('ZREMRANGEBYSCORE', key, 0, now - window)  -- drop what's aged out
local used = redis.call('ZCARD', key)
if used < limit then
    redis.call('ZADD', key, now, member)
    redis.call('PEXPIRE', key, window)
    return { 1, limit - used - 1, 0 }
end
```

The window slides continuously, so there is no boundary to exploit.

**Why Lua:** those are three operations that must be atomic. Done as separate
round trips from Java, two concurrent requests can both read `used = 59` and both
be allowed. Redis executes a Lua script atomically — this is the canonical reason
to use Redis scripting, and it is a very common interview question.

**Fail-open:** if Redis is unreachable, the limiter allows the request. A rate
limiter that takes the whole API down when Redis hiccups is a worse outage than
the abuse it defends against.

> There is a real bug worth telling as a story here. The Lettuce pool was
> configured with `max-active: 16` but no `max-wait`, and Spring's default is
> `-1` — wait forever. The pool got exhausted and every request that touched
> Redis blocked indefinitely. Because the rate limiter runs on *every* `/api/v1`
> request, the entire API stopped responding while Redis itself sat idle and
> healthy. And the fail-open never triggered, because **blocking is not an
> exception**. The fix was a bounded `max-wait: 2s`, so exhaustion surfaces as an
> error the fail-open can catch. There is now a config test asserting the wait is
> bounded.
>
> Tell this story if asked "tell me about a bug you found". It has everything: a
> non-obvious cause, a wrong assumption about a default, a safety mechanism that
> could not fire, and a regression test.

### (c) View counting — keeping reads from becoming writes

Viewing a listing is the highest-frequency operation in the product. Doing
`UPDATE properties SET view_count = view_count + 1` per view puts a **row lock on
the most popular listings** — precisely the rows under most contention.

Instead: increment a Redis hash, and a scheduled job folds the accumulated counts
back into Postgres in batches. The drain uses `RENAME` to atomically take the
pending hash and reset the accumulator, so views arriving during the flush are
not lost.

Views are deduplicated per viewer for 30 minutes, so a refresh loop cannot inflate
a listing's rank. A separate sorted set per day powers "trending today".

### What it costs

- Views are approximate and can be lost if Redis dies between flushes. For a view
  counter that is completely acceptable; for money it would not be, which is why
  money is never in Redis.
- Cache invalidation is now a thing you must get right on every write path.

---

## 12. Deep dive: authentication

**Code:** `auth/jwt/JwtService.java`, `auth/RefreshTokenStore.java`,
`auth/AuthService.java`

### The trade-off

| | Stateless JWT | Server-side session |
| --- | --- | --- |
| Validation | No I/O — verify signature | Lookup per request |
| Revocation | **Impossible before expiry** | Immediate |

You cannot have both. This system takes both, by using each for what it is good
at:

- **Access token**: JWT, HS256, **15-minute** TTL. Validated with no I/O. Cannot
  be revoked — so it is short-lived, and 15 minutes is the blast radius.
- **Refresh token**: opaque id, **30-day** TTL, tracked in Redis. Every use
  **rotates** it: the old one is revoked and a new one issued.

Because refresh state lives in Redis under `nivas:refresh:user:{id}`,
"sign out everywhere" is a real operation — delete the user's set, and every
refresh token dies. The access tokens still work for up to 15 minutes, and you
should say so rather than claim instant global revocation.

### Why rotation matters

If a refresh token is stolen and used, the legitimate user's next refresh fails —
because the token was rotated by the attacker. That failure is a **detectable
signal** that a theft occurred, which a non-rotating scheme simply does not give
you.

### Other details worth knowing

- Login is **constant-time against unknown emails** — it does not return faster
  for an address that does not exist, which would otherwise let anyone enumerate
  registered users.
- Emails are normalised to lowercase in the `User` constructor with
  `Locale.ROOT`. Not `toLowerCase()` with the default locale: in a Turkish
  locale, `"I".toLowerCase()` produces a dotless `ı`, so the same email compares
  differently depending on server locale. This is a genuinely nasty class of bug.

---

## 13. Deep dive: selling position as inventory

**Code:** `db/migration/V3__billing_and_analytics.sql`,
`placement/PlacementService.java`, `home/HomeService.java`
**ADR:** `docs/adr/0006-placement-slots.md`

This is the most distinctive part of the system. If you only master one deep
dive, make it this one — it is the part an interviewer is least likely to have
seen before, and it is the part where the reasoning is most obviously *design*
rather than *plumbing*.

### The problem

Sellers pay for position. The premium product, "Audience Maximizer", gives one
advertiser the **entire home page of a city**, exclusively, for a period.

### The obvious solution — and why it fails

```sql
ALTER TABLE properties ADD COLUMN promoted boolean;
ALTER TABLE properties ADD COLUMN promotion_tier varchar(20);
ALTER TABLE properties ADD COLUMN is_exclusive boolean;
```

Now: two sellers buy exclusivity for Mumbai for overlapping weeks. Both rows have
`is_exclusive = true`. **There is no correct answer** — the data model permits a
state the business forbids.

Worse, the tie-break gets invented at *render* time ("show whichever was bought
first"), so which advertiser is honoured depends on which code path runs. Two
pages can disagree. And you have sold, and been paid for, a guarantee you cannot
deliver.

The deeper error: **exclusivity is not a property of the listing.** It is a
property of a *position, in a city, over a period* — which is the thing that was
actually sold.

### What this system does

Model the thing that is sold.

```mermaid
erDiagram
    PLACEMENT_SURFACES ||--o{ PLACEMENTS : "defines capacity"
    PACKAGES ||--o{ PACKAGE_SURFACES : "buys N slots on"
    PACKAGES ||--o{ ORDERS : "sold as"
    ORDERS ||--o{ PLACEMENTS : "books"
    PROPERTIES ||--o{ PLACEMENTS : "promoted by"

    PLACEMENT_SURFACES {
        varchar code PK "CITY_HOME_HERO"
        int capacity "1"
        bool city_scoped
    }
    PLACEMENTS {
        uuid id PK
        varchar surface
        varchar city
        smallint slot_index
        daterange period "GENERATED, half-open"
        varchar status
    }
```

A `placements` row is **one slot, on one surface, in one city, for one date
range**. Surfaces declare capacity: `CITY_HOME_HERO` has 1 slot,
`CITY_HOME_FEATURED` has 6.

**Exclusivity now needs no code at all.** An Audience Maximizer is not a special
case — it is a package that buys *every* slot on that city's home page (1 hero +
6 featured). Once they are gone there is nothing left to sell. The "takeover"
flag the home page renders is **derived** — does one listing hold every hero
slot — not stored. There is no flag that can disagree with the bookings.

That is the insight worth articulating clearly in an interview: *I replaced a
rule that had to be enforced everywhere with a structure that makes violation
unrepresentable.*

### The constraint that makes it real

```sql
CONSTRAINT ex_placements_no_double_booking EXCLUDE USING gist (
    surface WITH =, city WITH =, slot_index WITH =, period WITH &&
) WHERE (status = 'ACTIVE')
```

Read it as: *no two active rows may have the same surface **and** the same city
**and** the same slot index **and** overlapping periods.*

- `EXCLUDE USING gist` — a generalisation of `UNIQUE`. `UNIQUE` compares with
  equality only; an exclusion constraint lets you use **any** operator, here
  `&&` (ranges overlap). This is the only way to express "no overlap" as a
  constraint.
- `btree_gist` extension — lets plain equality columns sit in a GiST index
  alongside the range.
- `WHERE (status = 'ACTIVE')` — partial, so a cancelled booking stops holding
  inventory without being deleted.
- `period` is a **generated column**, so it cannot drift from `starts_on`/`ends_on`.

### Half-open ranges: `[)`

`daterange(starts_on, ends_on, '[)')` includes the start, excludes the end. So a
booking starting the day the previous one ends does **not** overlap. With a
closed range, every slot would be unsellable for one day between bookings — which
in production looks like nothing more suspicious than an odd gap. There is a
test named `adjacentPeriodsDoNotCollide` for exactly this.

### Check-then-act, and why the constraint is still needed

The application checks availability before booking, so a buyer is told "sold out"
*before* paying. But that check and the insert are not atomic:

```
Buyer A: availability? → slot 0 free
Buyer B: availability? → slot 0 free      ← both were told the truth
Buyer A: INSERT slot 0                    ← succeeds
Buyer B: INSERT slot 0                    ← constraint rejects → 409
```

The advisory check is for **user experience**. The constraint is the
**guarantee**. Say it in exactly those terms — it shows you understand that
check-then-act is not a concurrency control.

> A bug found while writing tests: `insert()` caught *any*
> `DataIntegrityViolationException` and reported all of them as "that slot was
> taken while you were checking out". So a foreign-key violation from a bad order
> id was reported as a booking race — a message describing a race that had not
> happened, while the surface was completely free. Now only SQLSTATE `23P01`
> (exclusion violation) maps to that message; everything else rethrows. Good
> illustration of over-broad exception handling turning a real bug into a
> plausible lie.

### What it costs

- Slots must be **allocated**, not just counted.
- **Postgres-specific.** `daterange`, `EXCLUDE USING gist` and `btree_gist` have
  no portable equivalent. Moving databases means rebuilding this guarantee in
  application code — precisely what is being avoided.
- Capacity changes are migrations, not config.

---

## 14. Deep dive: payments and webhooks

**Code:** `billing/OrderService.java`, `billing/PaymentEventRecorder.java`,
`billing/gateway/PaymentGateway.java`
**ADR:** `docs/adr/0007-payments-and-webhooks.md`

```mermaid
sequenceDiagram
    autonumber
    participant S as Seller
    participant API as API
    participant PG as Postgres
    participant GW as Gateway

    S->>API: POST /checkout {packageCode}
    API->>GW: create order
    API->>PG: INSERT orders (status=PENDING)
    API-->>S: orderId, gatewayOrderId, PUBLIC key
    Note over S,GW: payment happens on the provider's hosted page —<br/>no card data ever reaches our server

    GW->>API: POST /payments/webhook + HMAC signature
    API->>API: verify HMAC (MessageDigest.isEqual)
    API->>PG: INSERT payment_events (REQUIRES_NEW)<br/>UNIQUE (gateway, event_id)
    alt duplicate event id
        API-->>GW: 200 (replay — inert)
    else first time, signature valid
        API->>PG: order.markPaid()
        API->>PG: grant subscription / book slots
        API-->>GW: 200
    end
```

### The four rules

**1. The client is never believed.** A browser reporting "payment succeeded"
changes nothing. Only a signature-verified webhook grants entitlements. This is
the security boundary of the whole billing subsystem: a public, unauthenticated
endpoint whose entire job is to hand out paid entitlements.

**2. Constant-time signature comparison.** `MessageDigest.isEqual`, not
`String.equals`. A byte-by-byte comparison that returns early leaks the correct
signature to anyone willing to time enough requests.

**3. Idempotency at two levels.**
- A unique index on `(gateway, event_id)` over verified deliveries — the same
  event twice inserts nothing.
- `Order.markPaid()` returns false if already paid — catches a *different* event
  id describing the same payment, which the first check cannot see.

Providers retry until they get a 2xx, so replays are **normal traffic**, not an
attack.

**4. Failed signatures are recorded too.** A forged or misconfigured webhook is
exactly the thing worth being able to inspect afterwards. But a rejected
delivery does not reserve the event id, or anyone could post an id first and
make the provider's genuine delivery look like a replay.

### The `REQUIRES_NEW` bug, worth telling

The event insert runs in its own transaction (`Propagation.REQUIRES_NEW`).
Originally it did not, and the duplicate-key violation was caught inline — but in
Postgres, **a constraint violation aborts the whole transaction**. Catching the
exception in Java does not un-abort it; the transaction is marked rollback-only
and every subsequent statement fails. So a replayed webhook — which should be a
quiet no-op — returned a **500**, and the provider then retried it, forever.

Fix: record the event in a separate transaction, so its failure cannot poison the
caller's. There is an integration test that replays a webhook and then delivers a
*different* valid one, asserting the second still works.

### The gateway port

`PaymentGateway` is an interface; `MockPaymentGateway` is the default. The mock
is **not a stub** — it signs with real HMAC-SHA256 and verifies through the same
code path, so the tests exercise the real signature logic rather than a bypass.
Anyone can clone the repo and run the entire purchase flow with no provider
account, no keys, and no possibility of a real charge.

---

## 15. Deep dive: seller analytics

**Code:** `analytics/SellerAnalyticsService.java`,
`analytics/MarketComparisonService.java`

Four decisions worth defending:

**Every figure carries the previous period.** "412 views" means nothing; "412, up
from 300" is actionable.

**Percent change is `null`, not `0`, when there is no baseline.** "Up 100%" from
zero is not information.

**Conversion is `null` when nobody has looked.** Zero would read as a verdict on
a listing that has not had its chance yet.

**The daily series is gap-filled with zeroes.** Without it, a chart draws a
straight line between two distant points, which reads as steady traffic on days
that had none. The chart would be lying.

### Two SQL details

**Views and leads are counted in separate subqueries**, then joined. Joining both
collections directly to `properties` multiplies them — 3 views × 4 leads = 12
rows — and the numbers come out *silently, plausibly* wrong. (The same Cartesian
trap bit the detail endpoint earlier: a listing with 3 images and 3 amenities
returned 9 images.)

**Market comparison uses percentiles, not a mean.** Property prices are heavily
right-skewed; a couple of penthouses drag an average far above what a typical
buyer sees. Below three comparables it says "not enough data" rather than
describing the sample as if it were the market.

---

## 16. The numbers

Memorise this table. Vague claims collapse under one follow-up question.

| Metric | Value | Conditions |
| --- | --- | --- |
| Search p50 | 9 ms | 50 VUs, 4 min |
| Search p95 | **27 ms** | same |
| Search p99 | 41 ms | same |
| Requests | 12,093 | 0 failed |
| Throughput | ~50 rps | rate-limit headroom, not a ceiling |
| Tests | **124** | 80 unit + 44 integration |
| Integration infra | real | Postgres, ES, Redis, Kafka via Testcontainers |
| Catalogue in benchmark | 36 listings | **say this** |

That last row matters. 27 ms p95 over 36 listings is not a claim about scale, and
saying so before you are asked is a mark of someone who reads their own
benchmarks honestly. What it *does* demonstrate is that the query shape is sound
and nothing pathological happens under concurrency.

> There is a benchmarking story here too. The first run looked excellent until it
> turned out **73% of requests were being rejected by the rate limiter** — all
> virtual users shared one client IP, so they shared one bucket, and the fast
> responses were mostly 429s. Fixed by giving each VU a distinct
> `X-Forwarded-For` and excluding 429s from the latency trend. The first numbers
> were flattering and meaningless.
>
> This is a genuinely good answer to "tell me about a time you were wrong".

---

## 17. Where this breaks

Interviewers respect knowing your own limits far more than claiming there are
none. Have these ready.

| Bottleneck | Symptom | What I'd do |
| --- | --- | --- |
| Outbox relay is a single poller per instance | Backlog gauge climbs | Partition the outbox by hash and shard pollers |
| Every listing change is a full snapshot on Kafka | Topic volume tracks write volume × document size | Compact the topic by listing id; coalesce bursts per listing |
| One ES index, one shard | Query latency rises past ~10M docs | More shards, or an index per city; the alias swap already makes a reindex zero-downtime |
| Cache stampede | 100 requests miss the same key at once | Request coalescing or probabilistic early expiry |
| `properties` is one big table | Slow writes as it grows | Partition by status or city |
| Payment fulfilment is synchronous in the webhook | Slow fulfilment risks a provider timeout | Record + 200 immediately, fulfil from a queue |
| Analytics queries hit the primary | Reporting competes with serving | Read replica, or roll up nightly |

The most honest thing to add: **none of these are problems at the current scale**,
and adding the machinery now would be speculative complexity. Knowing where the
next wall is, and choosing not to build for it yet, is the actual skill.

---

## 18. Known limitations

Volunteer these. It is the fastest way to be trusted.

- **The benchmark dataset is tiny** (36 listings). Latency numbers demonstrate
  query shape, not scale.
- **Single-node everything.** No HA, no failover, no multi-region.
- **No refunds.** Cancelling an order releases its slots; money moving back is
  not modelled.
- **Mock payment gateway by default.** The signature path is real; the provider
  is not.
- **Saved-search alerts log rather than send email.** The watermarking is real,
  the SMTP integration is not.
- **No CDN or image pipeline.** Image URLs are stored, not processed.
- **Search relevance is untuned by real data.** Boosts are reasoned, not
  A/B-tested. Real tuning needs click data.
- **`slot_index` allocation is first-free, not chosen.** A buyer cannot pay more
  for slot 0 over slot 5.

---

## 19. Interview question bank

Answer these out loud. If an answer takes more than about 90 seconds, it is too
long.

### Architecture

1. Why two data stores? What breaks if you use one?
2. Walk me through what happens when a seller publishes a listing.
3. How do you know Elasticsearch is not lying to you?
4. Elasticsearch is wiped. What happens? *(Rebuild from Postgres; the endpoint
   exists; search degrades until it completes.)*
5. Why is search served from ES but the detail page from Postgres?

### The outbox

6. What is a dual write and why is it a problem?
7. Why can't you just wrap both writes in a transaction?
8. Exactly-once or at-least-once? How do you cope?
9. What does `FOR UPDATE SKIP LOCKED` do and why is it needed?
10. Two updates to one listing are processed out of order. What happens?
11. The indexer uses the event payload. Why is that safe, and how are removals handled?
12. Kafka is down for an hour. What happens? *(Outbox accumulates; backlog gauge
    climbs; nothing is lost; drains on recovery.)*

### Search

13. Why edge-ngram on the index side but not the query side?
14. Why apply synonyms at search time rather than index time?
15. Why must filters not be in the `must` clause?
16. What does `dynamic: strict` protect you from? *(Tell the geo_point story.)*
17. How do you return facets without a second query?

### Redis

18. Why is a fixed-window rate limiter wrong?
19. Why does the limiter have to be a Lua script?
20. What happens if Redis goes down? *(Fail-open — and tell the pool story.)*
21. Why not increment a view counter in Postgres?
22. Why is the cache manager transaction-aware?

### Auth

23. JWT versus sessions — what did you give up?
24. How do you revoke an access token? *(You don't — 15-minute TTL is the blast
    radius. Refresh tokens are revocable.)*
25. Why rotate refresh tokens?

### Placements — expect the most probing here

26. Why not a `promoted` boolean?
27. Explain the exclusion constraint. What does `&&` do?
28. Why `[)` and not `[]`?
29. You check availability before booking. Why is the constraint still needed?
30. How is an exclusive takeover implemented? *(It isn't — it's buying every
    slot. This answer lands well.)*
31. How would you support paying more for a better slot position?

### Payments

32. Someone POSTs a fake webhook. What stops them?
33. The provider sends the same event five times. What happens?
34. Why constant-time signature comparison?
35. Where is card data stored? *(Nowhere. It never reaches the server.)*

### Judgement

36. What would you do differently? *(§18 — have three ready.)*
37. What was the hardest bug? *(Redis pool wedge, or the ES mapping.)*
38. What would you build next?
39. Where does this break at 100× scale? *(§17.)*

---

## 20. A study plan

Seven days, about an hour a day. Do not skip the "say it out loud" steps — they
are the entire point.

**Day 1 — the shape.** Read §2–§5. Draw the §5 diagram from memory. Redraw it
until you can do it without looking. Say the §2 pitch out loud five times.

**Day 2 — the write path.** Read §6–§7. Open `catalog/PropertyService.java` and
find the transaction that writes the listing and the outbox row together. Then
`outbox/OutboxRelay.java`. Narrate the write path out loud, start to finish.

**Day 3 — the outbox.** Read §9. Open `indexing/PropertyIndexer.java`. Answer
questions 6–12 out loud. Focus on 8 and 10 — they are the ones that separate
memorised from understood.

**Day 4 — search.** Read §10. Open `resources/elasticsearch/property-mapping.json`
and read it top to bottom; it is not long. Answer 13–17.

**Day 5 — placements.** Read §13 and ADR 0006. Open `V3__billing_and_analytics.sql`
and read the `placements` table definition until the constraint reads naturally.
Answer 26–31. Spend real time here — this is your differentiator.

**Day 6 — Redis, auth, payments.** Read §11, §12, §14. Answer 18–25 and 32–35.

**Day 7 — the honest bits.** Read §16, §17, §18. Memorise the numbers table.
Prepare three limitations and one bug story you can tell well. Then run the whole
bank in §19 end to end.

### Two things to actually do with the running system

Understanding survives much better when you have watched it happen.

**Break the pipeline on purpose.** Stop Kafka (`docker stop nivas-kafka`), publish
a listing, and watch the outbox backlog climb while the API keeps serving. Start
Kafka again and watch it drain. You will never forget what the outbox buys you.

**Watch the constraint fire.** Run `scripts/demo-billing.py`. It buys an Audience
Maximizer for a city, then tries to buy a second one and gets a 409. That 409 is
the exclusion constraint doing its job.

---

## Appendix: file map

| Concept | File |
| --- | --- |
| Listing write + outbox | `catalog/PropertyService.java` |
| Outbox relay | `outbox/OutboxRelay.java` |
| Claim query | `outbox/OutboxEventRepository.java` |
| Indexer | `indexing/PropertyIndexer.java` |
| Index mapping | `resources/elasticsearch/property-mapping.json` |
| Query construction | `search/PropertyQueryBuilder.java` |
| Rate limiter | `resources/redis/sliding-window-rate-limit.lua` |
| View counters | `analytics/ViewCounterService.java` |
| Refresh tokens | `auth/RefreshTokenStore.java` |
| Slot schema | `db/migration/V3__billing_and_analytics.sql` |
| Booking | `placement/PlacementService.java` |
| Home composition | `home/HomeService.java` |
| Orders + webhook | `billing/OrderService.java` |
| Seller analytics | `analytics/SellerAnalyticsService.java` |
| Decisions | `docs/adr/` |
