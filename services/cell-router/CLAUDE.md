# services/cell-router (red zone via platform/edge review: security lead)

The edge router (stage G). Envoy Gateway terminates TLS/mTLS in front; this service:
1. matches the request to a contract operation (404/405 otherwise),
2. identifies the caller: client certificate subject (X-Forwarded-Client-Cert from the
   partners listener), OAuth 2.0 access token, or phone device proof (`device.go`, ADR-0020): a JWS signed with the enrolled device key, bound
   to method and path, checked against the FPID vault of the bank's cell (`ATTESTATION_MODE=device`;
   `stub` is for unit tests only).
   OAuth clients named `mer.<bank>.<merchant>` are merchants (caller class `merchant`, ADR-0017);
   other clients must be listed in their bank's tenant file,
3. checks the caller class may use the operation (`policy.go`),
4. refuses suspended banks and writes without Idempotency-Key, applies the bank's rate limit,
5. strips credentials and forwards to the bank's cell with X-FacePal-Tenant/Cell/Caller/Client/Operation.

Contract changes: run `go test ./services/cell-router -run TestEnvoyRoutesAreCurrent -update`
to regenerate `platform/edge/generated/httproutes.yaml`.
Never log tokens, certificate subjects in full, or attestation tokens.
