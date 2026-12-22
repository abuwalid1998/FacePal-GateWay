# ADR-0075: The message trail is read from the bank each time

Date: 2026-12-22. Status: accepted. Stage U, module 3 (Transactions).

## Context

TX-05: "Message trail: pacs.008, pacs.002, pacs.028, camt.056 and camt.029 for the payment,
formatted and raw", and raw must equal the original byte for byte. FacePal sends the bank a
signed instruction, not ISO 20022: the bank's own orchestrator writes and receives the XML
(ADR-0019). So the originals exist at the bank only.

## Options

1. (a) The connector returns the messages when asked; (b) the bank sends FacePal a copy of each,
   which FacePal stores; (c) FacePal rebuilds messages from its own data.
2. On the connector: (a) a path of its own; (b) another act on `POST /v1/instructions`.
3. Banks whose orchestrator cannot list messages: (a) an optional part of the adapter, answered
   with 501; (b) required of every adapter.
4. Roles that see the journey but no customer data (VWR, ENG, AUD): (a) the messages with only
   technical fields in clear; (b) no access; (c) everything.

## Decision

1(a), 2(a), 3(a), 4(a).

- (b) would put names and IBANs of every customer in FacePal's database, for a screen opened a
  few times a day. (c) would not be the original, which is what the requirement asks for.
- `POST /v1/messages` on the connector takes the same signed, once-only JWT with act `messages`.
  Each path refuses the other's acts, so a read can never be sent where money moves. A shared path
  would have changed the answer's type, which is a breaking change for banks (oasdiff says so).
- The engine asks, keeps nothing and logs no content. It adds a formatted view made from the XML,
  with DTDs refused. Card payments have no ISO 20022 trail and answer an empty list.
- The BFF needs `journey.view`, as the BRD's matrix has it. Without `customer.unmasked` a reader
  gets an allow-list of ISO element names in clear, "…" for every other value, and no raw XML.
- The page asks only when someone opens the trail. Each opening is audited (`payment.messages`).

## Consequences

- When the bank's connector is down the trail cannot be read; the page says so.
- A bank's own orchestrator needs a way to list messages, or its dashboard says that it has none.
