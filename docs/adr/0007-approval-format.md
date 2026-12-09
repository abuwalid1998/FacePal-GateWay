# ADR-0007: Signed approval as ES256 compact JWS with a hashed liveness record

- Status: proposed (security lead and cryptography reviewer: red zone)
- Date: 2026-12-09
- Deciders: security lead, solution architect
- Stage: C, J

## Context
The phone signs a challenge covering request ID, amount and currency, merchant, terminal,
source account reference, nonce, timestamp, device and key ID, and a hash of the liveness
evidence (docs/design/customer-journey.md, "What the signature covers"). Keys are ECDSA P-256 in
Secure Enclave or StrongBox. The bank verifies FacePal's instructions as ES256 JWTs with JWKS.

## Options considered
1. Raw ECDSA signature over canonical JSON (RFC 8785): compact, but every platform must implement
   identical canonicalisation.
2. Compact JWS (RFC 7515) with ES256: the signed bytes travel with the signature, so no
   canonicalisation; well supported by CryptoKit, Android Keystore + Nimbus, and Go.
3. COSE: smaller, fewer server libraries.

## Decision
Option 2. Header `{"alg":"ES256","kid":"<key id>","typ":"facepal-approval+jws"}`; payload is
the challenge (`contracts/challenge.schema.json`). The liveness evidence record travels as
base64url bytes beside the JWS; the challenge carries `liveness_evidence_sha256`, the base64url
SHA-256 of those exact bytes. Signatures are the 64-byte R||S form required by JWS; Android and
iOS DER signatures are converted in the SDK. The server accepts only `ES256`, never `none` or
HMAC.

## Consequences
The SDK must convert DER signatures to R||S (stage P). The gateway's own links and bank
instructions use the same JOSE stack (Nimbus) with keys reached through PKCS#11.
