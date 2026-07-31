# 6. Promotion is slot inventory, enforced by an exclusion constraint

**Status:** accepted

## Context

Sellers can pay for position: above search results, on a city home page, or — for
an Audience Maximizer — for the whole of a city's home page, exclusively.

The obvious modelling is a flag on the listing: `promoted`, `promotion_tier`,
`is_exclusive`. It works until two sellers buy the same exclusivity for the same
city in the same week, at which point there is no correct answer and the code has
to invent one. Worse, the invention usually happens at render time, so which
advertiser is honoured depends on which page they look at.

The exclusivity is also not a property of the listing. It is a property of a
**position, in a city, over a period** — the thing that was actually sold.

## Decision

### Position is inventory, not a flag

A `placements` row is one slot on one surface, in one city, for one date range:

```sql
surface     varchar(32)  -- CITY_HOME_HERO, CITY_HOME_FEATURED, SEARCH_TOP, ...
city        varchar(80)  -- '' for surfaces that are not city-scoped
slot_index  smallint     -- 0..capacity-1 for that surface
period      daterange GENERATED ALWAYS AS (daterange(starts_on, ends_on, '[)')) STORED
```

Surfaces declare a capacity (`CITY_HOME_HERO` has one slot; `CITY_HOME_FEATURED`
has six). A package declares how many slots on which surfaces it buys.

### Exclusivity needs no code

An Audience Maximizer is not a special kind of booking. It is a booking of
**every** slot on a city's home page. Once they are gone there is nothing left to
sell, so exclusivity falls out of the inventory rather than being enforced by a
rule someone has to remember.

The takeover flag the home page renders is *derived* — one listing holding every
hero slot — not stored. There is no state that can disagree with the bookings.

### The database is the guarantee

```sql
CONSTRAINT ex_placements_no_double_booking EXCLUDE USING gist (
    surface WITH =, city WITH =, slot_index WITH =, period WITH &&
) WHERE (status = 'ACTIVE')
```

`btree_gist` allows the equality columns and the range overlap in one index. The
partial predicate means a cancelled booking stops holding inventory without
having to be deleted.

The application still checks availability first, so a buyer is told "sold out"
before paying rather than after. But that check and the insert are not atomic, and
two concurrent buyers can both be told a slot is free. Only the constraint settles
it — the loser gets a 409 and nobody is charged.

### The period is half-open

`[)`, so a booking starting the day the previous one ends does not overlap. A
closed range would make every slot unsellable for one day between bookings, which
would show up as nothing more suspicious than an odd gap.

## What it costs

- **Slots must be allocated, not just counted.** Booking picks specific indices,
  which is more work than incrementing a counter.
- **Postgres-specific.** `daterange`, `EXCLUDE USING gist` and `btree_gist` have
  no portable equivalent. Moving databases would mean rebuilding this guarantee in
  application code, which is precisely the thing being avoided.
- **Fixed capacity per surface.** Adding a seventh featured slot is a migration,
  not a config change. That is the right trade for inventory that is sold.
- **Date-ranged, so "now" matters.** Reads filter by `period @> CURRENT_DATE`,
  and a long-running process must not cache what is live across a day boundary.

## Rejected

- **A `promoted` boolean on the listing.** No notion of period or city, and no
  way to express exclusivity without inventing tie-breaks at render time.
- **Application-level locking around booking.** Correct only while exactly one
  instance is running, which is the deployment this architecture does not assume.
- **Deciding placement at query time by price paid.** Makes every home page render
  an auction, and gives a seller who paid for exclusivity no guarantee they can
  point at.
