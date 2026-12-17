# 9. Promoted placements: one service sells, one serves, one counts

**Status:** accepted (round 2; tech-design §A4, DEC-55 as amended by DEC-96)

## Context

[ADR 0006](0006-placement-slots.md) made promotion slot inventory: a placement is
one slot on one surface, in one scope, for one half-open date range, and an
exclusion constraint makes double booking impossible. Round 1 sold three
surfaces (the city and national home pages) and showed them with a lookup.

Round 2 sells promotion where it competes with organic results: above search
results, beside them, on a locality hub, in the similar-homes rail of a
competitor's listing and in saved-search alert emails. That raises three
questions the home pages never did:

1. **Relevance.** A paid card above results for "2 BHK in Koramangala under
   ₹45,000" must be a 2 BHK in Koramangala under ₹45,000. Payment must never
   change organic order, totals or facets.
2. **Honest counting.** Sellers are shown impressions, clicks and leads per
   placement. A count that a bot, the seller themselves or a page refresh can
   inflate is a count we would be charging against.
3. **Privacy.** Counting must not need a cookie, an IP address or a user id next
   to the figures.

## Decision

### Three services, three jobs

| Job | Service | What it owns |
| --- | --- | --- |
| **Sell** | monetization | Packages, checkout, slots (`placements`), the delivery gate (PL-10), release, pause, move, credit notes. `GET /internal/placements/live` answers what holds a surface today. |
| **Serve** | search | `GET /api/v1/search/promoted` and `POST /internal/search/promoted` (alerts). Matching (PL-1, PL-2, PL-3), rotation and de-duplication (PL-6, PL-7), signed impression tokens. Organic search code is not touched. |
| **Count** | analytics | The beacon (`POST /api/v1/analytics/promotion-events`), email clicks (`POST /api/v1/analytics/promotion-clicks`), bot, self-view and rate filters, `placement_daily`, lead attribution, eligibility days. `GET /internal/analytics/placements/stats` feeds the seller's report. |

Each job sits with the data it needs. Selling needs transactions over orders and
inventory; serving needs the search index; counting needs a write path that can
absorb beacons without touching either.

### Serving uses the organic query, as a filter

The serve endpoint parses its query string with the same `SearchRequestBuilder`
as `/api/v1/search` and builds the same bool query with `PropertyQueryBuilder`,
free text included. It then wraps that whole query as a non-scoring `filter`
and adds `ids ∈ live placements for the surface`, `status = ACTIVE` and the
scope (`citySlug` or the global `localitySlug`). Sort, page and size are
ignored.

So a promoted listing can only appear if it would appear somewhere in the
organic results of the same query (PL-2 by construction), and only while it is
ACTIVE in the index (PL-1). There is no fallback: when nothing eligible
matches, the slot stays empty. The similar rail has its own filter over the
viewed listing (same city and listing type, property-type group, ±1 bedroom,
±25 % price, never the same owner, never when the viewed listing opted out).

`/api/v1/search` is untouched; an IT asserts its responses are byte-identical
with and without live placements (PL-5).

### Rotation without caching the order

search caches the placement list per (surface, scope) for 30 s
(`NIVAS_PROMOTED_PLACEMENT_CACHE_TTL`) and shuffles the eligible set on every
response. The list of who paid changes rarely; who goes first should change
every time. A listing appears at most once among the promoted cards of one
response.

### Fail open, fast

The call to monetization has a 300 ms timeout (`NIVAS_PROMOTED_TIMEOUT`) behind a
circuit breaker. On failure the endpoint answers 200 with empty slots and
`max-age=10`. A slow billing service costs a page its promotion, never its
results. The web adds its own timeouts (500 ms in SSR, 2 s on the client).

### Signed tokens instead of identities

Each served card carries an impression token, `SignedTokens` purpose `promo`:
placement, surface, listing, scope, position and channel (`WEB`, `INAPP`,
`EMAIL`), HMAC-signed with `NIVAS_PROMOTION_TOKEN_SECRET` (rotation through
`…_PREVIOUS`). WEB and INAPP tokens live 24 h, longer than any ISR or CDN entry;
EMAIL tokens 30 days. The token holds no seller id and nothing about the viewer.
The response is never personalised and is cacheable (`public, max-age=60`).

### Counting: one row per page view, then an aggregate

The web fires IMPRESSION once per slot per page view (≥ 50 % visible for ≥ 1 s)
and CLICK on click, with a random `pageViewId`. analytics verifies every token
(one forged or expired token rejects the batch), then:

- silently drops bots (the shared `BotUserAgents` list), the seller viewing
  their own listing, and IPs above 120 events per minute
  (`NIVAS_PROMOTION_IP_EVENTS_PER_MINUTE`; counted in Redis under a SHA-256 of
  the IP, never stored). Drops still answer 202, so the reason does not leak;
- inserts `promotion_seen(page_view_id, placement_id, slot, type)` with
  `ON CONFLICT DO NOTHING`, and only when that inserted a row adds one to
  `placement_daily(placement_id, IST day, channel)` in the same transaction.
  `promotion_seen` is purged after 48 h.

Email impressions arrive as `PromotionEvent`s on `nivas.promotion.v1` when
notification-service hands an alert with a sponsor to SMTP, de-duplicated by
delivery id. Email clicks go through the web's `/r/[token]` route, an
edge-only write (DEC-88), counted once per token per 10 minutes.

A lead counts for a placement when the enquiry or reveal carries the token of a
promoted click on the same listing within 24 h; lead-service passes it through
in `LeadEvent.promotionToken` without reading it.

### Inventory follows the listing

A paid slot outlives its listing's state, and the rules for what happens are
part of the design rather than of the UI:

- **Closed** (sold, rented, archived or taken down, expired, back to draft):
  the placement is released, its slot goes back on sale, and a credit note
  covers the days not delivered (DEC-55).
- **Held for review** (a report hold, or any return to PENDING_REVIEW): the
  placement is paused (`paused_from`), keeps its slot and is not served. When
  the listing is restored the held days are credited (`REVIEW_HOLD`); the end
  date never moves, because the days after it may already be sold (DEC-96).
- **Moved** to another of the seller's listings: the old row ends, a new row
  continues the same booking (BE2-20).

Every one of these is driven by the listing replica in monetization, from the
`listing.changed` snapshots, so no service calls monetization to say a listing
changed.

### The gate decides what is sold, not what is served

`NIVAS_PLACEMENT_SURFACES_LIVE` lists the surfaces on sale. A package is offered
and checkout-able only if all its surfaces are live (409 `package_unavailable`
otherwise). Serving and counting ignore the gate, so a surface can be exercised
end to end in UAT, and an already-paid placement keeps running if its surface is
taken off sale.

## What it costs

- **Three services touch one product feature.** A change to what a placement is
  (a new surface, a new channel) touches monetization, search and analytics,
  and the web. The contracts between them (`/internal/placements/live`, the
  token payload, `PromotionEvent`) are the price of keeping each job next to its
  data.
- **Counts under-report, never over-report.** A beacon lost to a closed tab, an
  ad blocker or an analytics outage is not counted. That is the intended bias:
  we would rather show a seller too few impressions than bill against invented
  ones.
- **Rotation is only per response.** An ISR or CDN entry fixes the order for its
  lifetime (at most about a minute).
- **No frequency cap on the web.** A seeker can see the same promoted card on
  every results page they open. Alerts are capped (one sponsor per alert, the
  same listing at most once per seeker per 24 h).
- **Pauses cost money, not inventory.** A held placement keeps a slot that is
  not being shown, and every held day is credited back.

## Rejected

- **Ranking boosts inside the organic query.** Simple, and it makes payment
  change organic order and totals — the thing PL-5 forbids.
- **Serving from monetization.** It would need its own copy of the search index
  to apply PL-2, or a call to search per request in the other direction.
- **Counting in the serving path** (an impression per response). It counts
  responses, not views, and every CDN hit or prefetch would be billed.
- **A cookie or user id per impression** for de-duplication. A random page-view
  id that expires in 48 h is enough to stop refreshes and double beacons, and
  keeps the counts free of personal data (PL-9).
- **Extending the end date after a review hold.** The days after `ends_on` may
  already be booked by someone else; the exclusion constraint would refuse the
  extension or, worse, a manual fix would double-book.
