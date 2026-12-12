# ADR-0042: An operation may carry an optional checker; closing a case either way needs one

Status: Accepted (stage U part 5b)
Deciders: security lead (contracts, gateway-api, dashboard policy), fraud lead
Related: ADR-0026 (gateway-v1, maker-checker, `operations.json`), ADR-0041 (the Fraud centre),
BRD "Approval (maker-checker) rules", "Users, roles and permissions" (`fraud.confirm_close`)

## Context
Until now gateway-api knew one thing about a checker per operation: the contract's
`X-FacePal-Checker` header (required) or none, and every policy action on the operation had to
agree. ADR-0041 puts four dashboard actions on `updateFraudCase`. `close_case_as_fraud` (FRA
makes, FRM or CMP checks), `update_fraud_case` (move to INVESTIGATING, no checker) and
`reopen_case` (FRM alone). The contract asked for a checker on every call, so
`update_fraud_case` and `reopen_case` could never be sent. `proposeRuleChange` had the opposite
gap: ADR-0041 gives it FRM as checker, but its contract had no checker header at all.

The BRD's permission is `fraud.confirm_close`: confirm or close. ADR-0041 named only "closing
as fraud" as needing the checker, which leaves closing as genuine unguarded by the same rule.

## Options considered
1. How one operation serves actions with and without a checker: (a) split `updateFraudCase`
   into separate operations (a breaking change and a new path per action); (b) an optional
   checker header: gateway-api checks it whenever it is sent, requires it where every action on
   the operation has one, and the owning service refuses the changes that need one;
   (c) let gateway-api read the body to decide (it would have to understand every service's
   request).
2. Which case changes need the checker: (a) confirming fraud only; (b) any closing.

## Decision
- **1(b).** A new contract parameter `CheckerOptional` (the same `X-FacePal-Checker` header,
  not required). It is additive: oasdiff finds no breaking change.
  - `updateFraudCase` uses it instead of `Checker`; `proposeRuleChange` gains it.
  - `operations.json` marks an operation `checker_optional` when its contract header is optional
    and at least one policy action on it has no checker. gateway-api then forwards without a
    checker when none is sent, and checks one that is sent exactly as before (signature,
    action ID, body hash, not the maker, a role that may check).
  - Where every action on such an operation has a checker (`proposeRuleChange`), it stays
    required at the gateway (CHECKER_REQUIRED).
  - The owning service is the second guard: the risk engine refuses a closing without a checker
    whose base role is FRM or CMP and who is not the maker, and a rule change without an FRM
    checker. CatalogTest accepts either policy shape only on an optional header.
- **2(b).** Closing a case either way (CONFIRMED_FRAUD with a fraud reason, CLOSED with a
  closing reason) is `close_case_as_fraud` with a checker. The dashboard sends the status and
  the reason code as parameters; the maker's reason is the case's note.
  `update_fraud_case` only moves a case to INVESTIGATING (or adds a note).

## Consequences
- Moving to INVESTIGATING and reopening reach the risk engine; closing still needs two people.
- A caller that leaves the checker out of a closing is refused by the risk engine, not by the
  gateway. Any future operation with an optional checker must enforce it in its owner, and its
  owner's CLAUDE.md must say so.
- Closing as genuine now needs approval, which is stricter than ADR-0041 wrote; the BRD's
  `fraud.confirm_close` (FRA acts, FRM and CMP approve) reads that way.
