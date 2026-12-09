# ADR-0017: Merchant API, signed webhooks and refunds

- Status: proposed (solution architect and security lead: red zone)
- Date: 2026-12-09
- Deciders: solution architect, security lead, backend lead
- Stage: M

## Context
merchant-v1 (ADR-0008) defines what a merchant can call and what it receives. It does not say
how the edge tells a merchant's OAuth client from a bank's, how the merchant API learns what
happened to a payment that lives in the transaction engine, how the webhook secret is kept, what
stops a merchant pointing its webhook at an internal address, how a refund reaches the payer, or
what a webhook carries for a refund. The cell router mapped OAuth clients to banks only through
`oauth_client_ids` in `tenants/`, and let every OAuth client use payment-v1.

## Options considered
1. Merchant credentials at the edge: (a) list every merchant client in its bank's tenant file;
   (b) name merchant clients `mer.<bank>.<merchant>`, take the bank from the name, give them
   their own caller class, and let the merchant API check the merchant.
2. Payment outcomes to the merchant API: (a) a Kafka consumer of `facepal.payment.v1`;
   (b) the engine queues a "fact" in the transaction of every transition and pushes it to
   `POST /internal/v1/payment-events`, retrying until accepted.
3. The webhook secret: (a) a hash, as for a password; (b) encrypted with a derived Transit key.
4. Webhook targets: (a) any URL; (b) HTTPS only, private, loopback and link-local addresses
   refused at send time, no redirects, and a network policy that opens only public HTTPS.
5. Refunds: (a) a reversal (return) of the original instruction; (b) a new credit transfer from
   the merchant to the payer that names the original end-to-end ID.

## Decision
1b. The router maps `mer.<bank>.<merchant>` (bank `[a-z0-9-]{1,32}`, merchant
   `[A-Za-z0-9_-]{1,64}`) to the bank if the bank exists, with `X-FacePal-Caller: merchant`. A
   tenant file may not list a `mer.` client (the router refuses to start), so a bank cannot claim
   another bank's merchant. Merchant clients may call merchant-v1 only; payment-v1 and gateway-v1
   refuse them, and merchant-v1 refuses the dashboard and bank clients. The merchant API resolves
   the client (or a terminal's certificate subject) to a registered, active merchant of that bank:
   403 `MERCHANT_UNKNOWN` or `MERCHANT_SUSPENDED` otherwise.
2b. `merchant_notifications` rows are written with each transition and each new refund. A worker
   posts them in order with Idempotency-Key = fact ID and backs off 1 s × 2ⁿ up to 5 minutes; it
   never drops one. The merchant API applies a fact once (by ID) and moves a request only to a
   newer `seq`, so repeats and reordering change nothing. There is no consumer pipeline yet, and
   a push keeps long-poll latency to one hop.
3b. `whsec_` + 256 random bits, shown once. Stored encrypted with `transit/keys/merchant-api`,
   derived, context = merchant ID. The merchant API must sign, so it must read the secret back:
   a hash cannot do that.
4b. Checked when the URL is set and again before every send (DNS can change). Delivery timeout
   10 s. `WEBHOOKS_ALLOW_LOCAL` lifts the check for local tests only. The chart gains
   `networkPolicy.allowInternetHttps` (port 443, private and CGNAT ranges excluded).
5b. The engine accepts `POST /internal/v1/refunds`; the bank instruction carries
   `original_end_to_end_id`, and the bank (simulator) debits the merchant's account and credits
   the original payer's through iBURAQ. A refund needs a CREDITED or FINAL payment, the same
   currency, and no more than the amount not yet refunded (409 / 422). Partial refunds are
   allowed; the payment becomes REFUNDED once refunds equal its amount. A reversal does not
   exist in the iBURAQ flows the simulator models.

Also decided:
- Webhooks: `t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + body)>`. Every attempt of one event
  sends the same body bytes (so a receiver's de-duplication by `id` works) and is signed when it
  is sent (so a retry two hours later is inside the receiver's five-minute window).
  Retries after 10 s, 30 s, 1 m, 5 m, 15 m, 30 m, 1 h and 2 h; after the ninth attempt the
  delivery is FAILED. A `MERCHANT_NOTIFIED` event (facepal.merchant.v1) records each outcome.
- Webhook types from engine statuses: CREDITED → `merchant.credited`, FINAL → `payment.final`,
  DECLINED → `bank.rejected`, REJECTED → `iburaq.rejected`. `payment.cancelled` comes from a
  merchant's cancel; `payment.expired` from the request's expiry, which the merchant API learns
  from payment-request (410). `refund.created` carries `refund_id` and the refund's amount.
- Contract (merchant-v1, backward compatible): optional `refund_id` on WebhookEvent; responses
  the service really gives are now listed (400, 403 and 503 on create, 400 on result, 404 and
  503 on cancel, 400, 404 and 503 on refund).
- Sandbox keys: `POST /internal/v1/sandbox/merchants/{id}/keys` (internal, synthetic banks only)
  registers the OAuth client and a new webhook secret, answered once (`Cache-Control: no-store`).
  The same Idempotency-Key again is refused rather than replayed, so the secret is never stored
  in the idempotency table; a new key rotates it.
- Merchant Idempotency-Keys are scoped by merchant before they reach other services
  (`mer:<merchant>:<key>`, hashed when long), so two merchants cannot collide.
- Long-poll: virtual threads; a waiter wakes when a fact for its request commits, and re-reads
  the database every second in case the fact landed on another replica.

## Consequences
- `payment.final` needs reconciliation (stage V) to move payments to FINAL. Until then the
  merchant's signal to hand over goods is `merchant.credited`; the stage M e2e test shows that.
- The engine depends on the merchant API being reachable for facts; it keeps them until it is.
- A merchant client that the IdP issues but the merchant API does not know reaches the cell and
  gets 403 there, not at the edge.
- The merchant API holds webhook delivery until stage N's notification service takes it over;
  the delivery table and back-off move with it.

## Follow-ups
- Stage N: notification service owns delivery (same signature, same schedule).
- Stage S/U: merchant onboarding replaces the sandbox seed; the IdP registers `mer.` clients.
- Stage V: FINAL and `payment.final`.
- Cross-cell: a merchant of bank A taking a payment from a bank-B customer creates the request
  in A's cell, while the payment lives in B's (ADR-0016). Facts and refunds are routed within one
  cell today, which is enough for the sandbox (one cell); routing across cells is open.
