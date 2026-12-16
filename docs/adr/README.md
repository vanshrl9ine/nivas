# Architecture decision records

One file per decision that would be expensive to reverse, or that a reader would
otherwise reasonably assume was an oversight.

Each records the context, the decision, and — the part that usually gets left out
— **what it costs** and what was rejected. A decision without a stated downside is
usually a decision nobody actually made.

| # | Decision |
| --- | --- |
| [0001](0001-postgres-as-source-of-truth.md) | Postgres as the system of record, Elasticsearch as a derived index |
| [0002](0002-transactional-outbox.md) | Transactional outbox instead of dual writes |
| [0003](0003-jwt-and-refresh-tokens.md) | Stateless access tokens, stateful refresh tokens |
| [0004](0004-redis-usage.md) | Redis for caching, rate limiting and view counting |
| [0005](0005-search-relevance.md) | Search relevance and the index mapping |
| [0006](0006-placement-slots.md) | Promotion is slot inventory, enforced by an exclusion constraint |
| [0007](0007-payments-and-webhooks.md) | Payments: a gateway port, and the webhook as the only source of truth |
| [0008](0008-microservices.md) | Splitting the monolith into services: database per service, events that carry state, verified tokens everywhere |
| [0009](0009-promoted-placement-serving-and-counting.md) | Promoted placements: monetization sells, search serves with the organic query as a filter, analytics counts with signed tokens and no personal data |
| [0010](0010-vendor-adapters-and-media-storage.md) | Vendor adapters behind ports, off by default and refused in production as stand-ins; photos through presigned upload and server-side re-encoding |
