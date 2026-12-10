// Package verify checks FacePal's signed instructions before the bank sees them (O.2, ADR-0019):
// a strict ES256 compact JWS, a key from FacePal's JWKS chosen by kid, and the claims. Red zone.
package verify

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"regexp"
	"strings"
)

// InstructionType is the JWS typ FacePal gives instructions; nothing else is accepted.
const InstructionType = "facepal-instruction+jwt"

var (
	errFormat = errors.New("malformed instruction")
	b64part   = regexp.MustCompile(`^[A-Za-z0-9_-]+$`)
	kidForm   = regexp.MustCompile(`^[A-Za-z0-9._-]{1,80}$`)
)

// compact is a JWS read strictly before any key is looked up: three canonical base64url parts,
// a header of exactly alg ES256, kid and typ (no jwk, jku, x5c or crit that could point at another
// key), no duplicate members, and a 64-byte R||S signature.
type compact struct {
	kid       string
	signed    []byte
	payload   []byte
	signature []byte
}

func parseCompact(token string, maxLen int) (*compact, error) {
	if len(token) > maxLen {
		return nil, fmt.Errorf("%w: too long", errFormat)
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return nil, fmt.Errorf("%w: not a compact JWS", errFormat)
	}
	dec := make([][]byte, 3)
	for i, p := range parts {
		if !b64part.MatchString(p) {
			return nil, fmt.Errorf("%w: not base64url", errFormat)
		}
		b, err := base64.RawURLEncoding.Strict().DecodeString(p)
		if err != nil || base64.RawURLEncoding.EncodeToString(b) != p {
			return nil, fmt.Errorf("%w: not canonical base64url", errFormat)
		}
		dec[i] = b
	}
	members, err := uniqueObject(dec[0])
	if err != nil || len(members) != 3 {
		return nil, fmt.Errorf("%w: header must hold exactly alg, kid and typ", errFormat)
	}
	var h struct{ Alg, Kid, Typ string }
	if json.Unmarshal(dec[0], &h) != nil || members["alg"] == nil || members["kid"] == nil || members["typ"] == nil {
		return nil, fmt.Errorf("%w: header must hold exactly alg, kid and typ", errFormat)
	}
	if h.Alg != "ES256" || h.Typ != InstructionType || !kidForm.MatchString(h.Kid) {
		return nil, fmt.Errorf("%w: alg, typ or kid", errFormat)
	}
	if len(dec[2]) != 64 {
		return nil, fmt.Errorf("%w: signature must be 64 bytes", errFormat)
	}
	return &compact{kid: h.Kid, signed: []byte(parts[0] + "." + parts[1]), payload: dec[1], signature: dec[2]}, nil
}

func (c *compact) signedBy(k *ecdsa.PublicKey) bool {
	if k.Curve != elliptic.P256() {
		return false
	}
	d := sha256.Sum256(c.signed)
	r, s := new(big.Int).SetBytes(c.signature[:32]), new(big.Int).SetBytes(c.signature[32:])
	return ecdsa.Verify(k, d[:], r, s)
}

// uniqueObject reads one JSON object and refuses a member named twice: another parser could
// read the second where this one reads the first.
func uniqueObject(raw []byte) (map[string]json.RawMessage, error) {
	dec := json.NewDecoder(bytes.NewReader(raw))
	tok, err := dec.Token()
	if err != nil || tok != json.Delim('{') {
		return nil, errors.New("not an object")
	}
	out := map[string]json.RawMessage{}
	for dec.More() {
		k, err := dec.Token()
		if err != nil {
			return nil, err
		}
		name, _ := k.(string)
		if _, dup := out[name]; dup {
			return nil, fmt.Errorf("duplicate member %q", name)
		}
		var v json.RawMessage
		if err := dec.Decode(&v); err != nil {
			return nil, err
		}
		out[name] = v
	}
	if _, err := dec.Token(); err != nil {
		return nil, err
	}
	if dec.More() {
		return nil, errors.New("trailing data")
	}
	if _, err := dec.Token(); err == nil {
		return nil, errors.New("trailing data")
	}
	return out, nil
}
