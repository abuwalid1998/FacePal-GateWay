// Package actor verifies the signed acting-user headers of gateway-v1 (ADR-0026):
// X-FacePal-Actor on every dashboard action and X-FacePal-Checker on money-moving ones. The
// bank's dashboard BFF signs them with ES256 through Vault Transit; the gateway checks them
// against the public keys in the bank's tenant file (dashboard.actor_keys).
//
// A header is accepted only if every one of these holds:
//   - compact JWS, header exactly {alg: ES256, kid, typ}, a 64-byte R||S signature that verifies
//     with the tenant's key named by kid;
//   - iss "dashboard:<tenant>", aud "facepal-gateway", tenant = the caller's tenant,
//     op = the operation being called;
//   - issued at most 60 seconds before it expires, not expired, not issued in the future
//     (beyond a small clock skew), and its jti never seen before;
//   - for the checker: a different user from the actor, action = the request's Idempotency-Key
//     (the BFF's action ID) and req = base64url(SHA-256(body)).
package actor

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"math/big"
	"regexp"
	"strings"
	"sync"
	"time"
)

const (
	ActorType   = "facepal-actor+jwt"
	CheckerType = "facepal-checker+jwt"
	Audience    = "facepal-gateway"
	// MaxLifetime is the longest exp - iat a header may claim.
	MaxLifetime = 60 * time.Second
	maxHeader   = 4096
)

// Claims of a verified header. Base is the standard role a bank's cloned role derives from
// (equal to Role for the eleven standard roles).
type Claims struct {
	Iss    string `json:"iss"`
	Aud    string `json:"aud"`
	Sub    string `json:"sub"`
	Role   string `json:"role"`
	Base   string `json:"base"`
	Tenant string `json:"tenant"`
	Op     string `json:"op"`
	Iat    int64  `json:"iat"`
	Exp    int64  `json:"exp"`
	Jti    string `json:"jti"`
	Action string `json:"action,omitempty"`
	Req    string `json:"req,omitempty"`
}

// Error is a refusal with a stable code for the problem response. Its text never includes the
// header itself.
type Error struct{ Code string }

func (e *Error) Error() string { return e.Code }

func refuse(code string) error { return &Error{Code: code} }

// Keys finds a tenant's verification key by key ID.
type Keys interface {
	Key(tenant, kid string) (*ecdsa.PublicKey, bool)
}

// ErrReplay: the jti was used before.
var ErrReplay = errors.New("replayed")

// Replay remembers each jti until it expires. Use returns ErrReplay for a jti seen before.
type Replay interface {
	Use(ctx context.Context, jti string, until time.Time) error
}

// Verifier checks headers. Now defaults to time.Now; Skew to 5 seconds.
type Verifier struct {
	Keys   Keys
	Replay Replay
	Now    func() time.Time
	Skew   time.Duration
}

var (
	partRE = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)
	jtiRE  = regexp.MustCompile(`^[0-9a-f]{32}$`)
	idRE   = regexp.MustCompile(`^[A-Za-z0-9_.:@-]{1,80}$`)
	roleRE = regexp.MustCompile(`^[A-Z][A-Z0-9-]{1,39}$`)
)

// Actor verifies X-FacePal-Actor for operation op of tenant.
func (v *Verifier) Actor(ctx context.Context, tenant, op, header string) (Claims, error) {
	if header == "" {
		return Claims{}, refuse("ACTOR_REQUIRED")
	}
	c, err := v.verify(ctx, tenant, op, header, ActorType, "ACTOR")
	if err != nil {
		return Claims{}, err
	}
	if c.Action != "" || c.Req != "" {
		return Claims{}, refuse("ACTOR_INVALID")
	}
	return c, nil
}

// Checker verifies X-FacePal-Checker against the verified actor, the request's
// Idempotency-Key and its exact body.
func (v *Verifier) Checker(ctx context.Context, tenant, op, header string, actor Claims, idempotencyKey string, body []byte) (Claims, error) {
	if header == "" {
		return Claims{}, refuse("CHECKER_REQUIRED")
	}
	c, err := v.verify(ctx, tenant, op, header, CheckerType, "CHECKER")
	if err != nil {
		return Claims{}, err
	}
	if c.Sub == actor.Sub {
		return Claims{}, refuse("CHECKER_IS_MAKER")
	}
	if c.Action == "" || c.Action != idempotencyKey {
		return Claims{}, refuse("CHECKER_WRONG_ACTION")
	}
	sum := sha256.Sum256(body)
	if c.Req != base64.RawURLEncoding.EncodeToString(sum[:]) {
		return Claims{}, refuse("CHECKER_WRONG_BODY")
	}
	return c, nil
}

func (v *Verifier) verify(ctx context.Context, tenant, op, compact, typ, prefix string) (Claims, error) {
	bad := refuse(prefix + "_INVALID")
	if len(compact) > maxHeader {
		return Claims{}, bad
	}
	parts := strings.Split(compact, ".")
	if len(parts) != 3 {
		return Claims{}, bad
	}
	raw := make([][]byte, 3)
	for i, p := range parts {
		if !partRE.MatchString(p) {
			return Claims{}, bad
		}
		b, err := base64.RawURLEncoding.DecodeString(p)
		// Canonical base64url only, so one signature has one spelling.
		if err != nil || base64.RawURLEncoding.EncodeToString(b) != p {
			return Claims{}, bad
		}
		raw[i] = b
	}
	var hdr map[string]any
	if err := strictJSON(raw[0], &hdr); err != nil || len(hdr) != 3 || hdr["alg"] != "ES256" || hdr["typ"] != typ {
		return Claims{}, bad
	}
	kid, _ := hdr["kid"].(string)
	if kid == "" || len(kid) > 80 || len(raw[2]) != 64 {
		return Claims{}, bad
	}
	key, ok := v.Keys.Key(tenant, kid)
	if !ok {
		return Claims{}, refuse(prefix + "_UNKNOWN_KEY")
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	r, s := new(big.Int).SetBytes(raw[2][:32]), new(big.Int).SetBytes(raw[2][32:])
	if !ecdsa.Verify(key, digest[:], r, s) {
		return Claims{}, bad
	}
	var c Claims
	if err := strictJSON(raw[1], &c); err != nil {
		return Claims{}, bad
	}
	if c.Iss != "dashboard:"+tenant || c.Aud != Audience || c.Tenant != tenant {
		return Claims{}, refuse(prefix + "_WRONG_TENANT")
	}
	if c.Op != op {
		return Claims{}, refuse(prefix + "_WRONG_OPERATION")
	}
	if !idRE.MatchString(c.Sub) || !roleRE.MatchString(c.Role) || !jtiRE.MatchString(c.Jti) {
		return Claims{}, bad
	}
	if c.Base == "" {
		c.Base = c.Role
	}
	if !roleRE.MatchString(c.Base) {
		return Claims{}, bad
	}
	now := v.now()
	skew := v.Skew
	if skew == 0 {
		skew = 5 * time.Second
	}
	iat, exp := time.Unix(c.Iat, 0), time.Unix(c.Exp, 0)
	if !exp.After(iat) || exp.Sub(iat) > MaxLifetime || iat.After(now.Add(skew)) {
		return Claims{}, bad
	}
	if !exp.Add(skew).After(now) {
		return Claims{}, refuse(prefix + "_EXPIRED")
	}
	if err := v.Replay.Use(ctx, c.Jti, exp.Add(skew)); err != nil {
		if errors.Is(err, ErrReplay) {
			return Claims{}, refuse(prefix + "_REPLAYED")
		}
		return Claims{}, err
	}
	return c, nil
}

func (v *Verifier) now() time.Time {
	if v.Now != nil {
		return v.Now()
	}
	return time.Now()
}

// strictJSON refuses unknown fields for structs, duplicate keys and trailing data.
func strictJSON(b []byte, v any) error {
	if err := noDuplicateKeys(b); err != nil {
		return err
	}
	d := json.NewDecoder(bytes.NewReader(b))
	if _, isMap := v.(*map[string]any); !isMap {
		d.DisallowUnknownFields()
	}
	if err := d.Decode(v); err != nil {
		return err
	}
	if d.More() {
		return errors.New("trailing data")
	}
	return nil
}

func noDuplicateKeys(b []byte) error {
	d := json.NewDecoder(bytes.NewReader(b))
	t, err := d.Token()
	if err != nil || t != json.Delim('{') {
		return errors.New("not an object")
	}
	seen := map[string]bool{}
	for d.More() {
		k, err := d.Token()
		if err != nil {
			return err
		}
		key, _ := k.(string)
		if seen[key] {
			return errors.New("duplicate key")
		}
		seen[key] = true
		var skip json.RawMessage
		if err := d.Decode(&skip); err != nil {
			return err
		}
	}
	return nil
}

// MemoryReplay is a Replay for one process (tests, single-replica tools).
type MemoryReplay struct {
	mu   sync.Mutex
	seen map[string]time.Time
	Now  func() time.Time
}

func (m *MemoryReplay) Use(_ context.Context, jti string, until time.Time) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	if m.Now != nil {
		now = m.Now()
	}
	if m.seen == nil {
		m.seen = map[string]time.Time{}
	}
	for k, t := range m.seen {
		if t.Before(now) {
			delete(m.seen, k)
		}
	}
	if _, ok := m.seen[jti]; ok {
		return ErrReplay
	}
	m.seen[jti] = until
	return nil
}
