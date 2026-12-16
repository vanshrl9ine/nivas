# 7. Payments: a gateway port, and the webhook as the only source of truth

**Status:** accepted

## Context

Sellers buy listing packs and promotions. Money has to change hands, entitlements
have to be granted exactly once, and none of it can depend on a client being
honest about what happened.

Two things make this different from ordinary CRUD: the confirmation arrives
**asynchronously from a third party**, and the endpoint that receives it is
**public and unauthenticated**. Its entire job is to grant paid entitlements, so
it is the most attacker-interesting route in the application.

## Decision

### A port, with a mock as the default implementation

`PaymentGateway` is an interface with three methods — create an order, verify a
webhook signature, parse a webhook body. `MockPaymentGateway` is selected by
`nivas.payments.gateway=mock` and is the default.

The mock is not a stub. It signs with real HMAC-SHA256 against the configured
secret and verifies with the same code path, so the tests exercise the actual
signature logic rather than a bypass. Swapping in a real provider is a new
implementation of the port and a config change; nothing above it moves.

This also means the repository can be run end to end by anyone, with no account,
no keys and no possibility of a real charge.

### Card details never reach this application

Checkout creates an order server-side and returns the provider's order id and
**publishable** key. Payment happens on the provider's hosted checkout. The secret
never leaves the server, and no card number, CVV or expiry is ever received,
logged or stored. That is a deliberate scope reduction, not an omission.

### Only a verified webhook grants anything

The client is never believed. A browser that reports "payment succeeded" changes
nothing. The order moves to `PAID` and entitlements are applied only when a
webhook arrives whose HMAC matches, compared with `MessageDigest.isEqual` — a
byte-by-byte comparison leaks the correct signature to anyone patient enough to
time enough requests.

### Every event is recorded, including the rejected ones

`payment_events` has a unique index on `(gateway, event_id)` over deliveries
whose signature verified. A replay inserts nothing and fulfils nothing.
Providers retry until they get a 2xx, so replays are normal traffic, not an
attack.

Events are written even when the signature fails, because a forged or
misconfigured webhook is exactly the thing worth being able to inspect afterwards.
A rejected delivery does **not** reserve the event id. It used to: anyone who
posted an event id first (the endpoint is public), or a provider retry during a
secret rotation, made the genuine delivery look like a replay, and the order was
never fulfilled.

The recording runs in `REQUIRES_NEW`. Catching the duplicate-key violation inline
marks the surrounding transaction rollback-only, so the replay — which should be a
quiet no-op — returned a 500 instead. That was observed, not theorised.

### Idempotency has a second layer

`Order.markPaid` returns false if the order was already paid. The event-level
check cannot see a *different* event id describing the same payment; this can.

### A declined attempt is not the end of the order

`FAILED` can still become `PAID`. A buyer whose card is declined often retries
on the same provider order, so `payment.captured` can follow `payment.failed`.
That capture is fulfilled like any other; refusing it kept the money with no
order to show for it. A capture for an order that is already refunded is
acknowledged and recorded with a processing error for manual review, never
answered with a 4xx the provider would retry forever.

### Paid for, but sold out: refund, never strand

Checkout checks that a slot is free, but nothing holds it while the buyer is
on the provider's page, so two buyers can pay for the last one. The webhook
that loses the race books **nothing** (a package is all or nothing), moves the
order to `REFUND_DUE` in the same transaction, gives the coupon use back, asks
the provider for a refund keyed by the order id, and tells the buyer. If the
provider cannot be reached, the order stays `REFUND_DUE` and the billing job
asks again until it gets an answer; `REFUNDED` requires the provider's refund
id.

The booking itself uses `INSERT … ON CONFLICT DO NOTHING`, which the exclusion
constraint still arbitrates. An exception there would abort the Postgres
transaction, and nothing after it, including the record that money is owed,
could be written. That is exactly what used to happen: the webhook rolled
back, the provider's retry was treated as a replay, and a later sweep marked
the paid order "abandoned".

Rejected: holding slots from checkout until payment. Abandoned checkouts would
keep scarce inventory off sale for the length of the hold on every attempt,
which costs more than an occasional refund.

## What it costs

- **Fulfilment is asynchronous.** The UI cannot say "you now have five listings"
  the instant checkout returns. It says an order was created, and the entitlement
  appears when the webhook lands.
- **The shared secret is a real secret.** Leak it and the endpoint becomes a
  "grant me a package" API. It is validated for length at startup rather than
  merely for presence.
- **Local development needs the webhook delivered by hand.** `scripts/demo-billing.py`
  signs and posts one; against a real provider it would be a tunnel.
- **Refunds are not implemented.** Cancelling an order releases its slots, but
  money moving back is a provider-side flow this does not model.

## Rejected

- **Trusting a client-side success callback.** It is a request anyone can forge.
- **Polling the provider for order status.** Slower, rate limited, and still needs
  the same idempotency machinery.
- **Granting on checkout and reconciling later.** Every abandoned payment page
  becomes a free upgrade until reconciliation notices.
