package main

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/http"
	"strings"
	"sync"
	"time"
)

// JWTVerifier checks OAuth 2.0 client-credentials access tokens: ES256 or RS256 only, signed by
// a key from the issuer's JWKS, right issuer and audience, inside exp/nbf with 30 s leeway.
type JWTVerifier struct {
	jwksURL, issuer, audience string
	client                    *http.Client
	mu                        sync.Mutex
	keys                      map[string]crypto.PublicKey
	fetched                   time.Time
}

func NewJWTVerifier(jwksURL, issuer, audience string) *JWTVerifier {
	return &JWTVerifier{jwksURL: jwksURL, issuer: issuer, audience: audience,
		client: &http.Client{Timeout: 5 * time.Second}}
}

// Claims are the fields the router uses.
type Claims struct {
	Issuer   string          `json:"iss"`
	Audience json.RawMessage `json:"aud"`
	ClientID string          `json:"azp"`
	ClientI2 string          `json:"client_id"`
	Exp      int64           `json:"exp"`
	Nbf      int64           `json:"nbf"`
}

func (c Claims) Client() string {
	if c.ClientID != "" {
		return c.ClientID
	}
	return c.ClientI2
}

const leeway = 30

func (v *JWTVerifier) Verify(token string, now time.Time) (Claims, error) {
	var c Claims
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return c, errors.New("not a compact JWS")
	}
	var hdr struct {
		Alg string `json:"alg"`
		Kid string `json:"kid"`
	}
	if err := decodeSegment(parts[0], &hdr); err != nil {
		return c, err
	}
	if hdr.Alg != "ES256" && hdr.Alg != "RS256" {
		return c, fmt.Errorf("algorithm %q not allowed", hdr.Alg)
	}
	key, err := v.key(hdr.Kid)
	if err != nil {
		return c, err
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil {
		return c, err
	}
	sum := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	switch k := key.(type) {
	case *ecdsa.PublicKey:
		if hdr.Alg != "ES256" || len(sig) != 64 ||
			!ecdsa.Verify(k, sum[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
			return c, errors.New("bad signature")
		}
	case *rsa.PublicKey:
		if hdr.Alg != "RS256" || rsa.VerifyPKCS1v15(k, crypto.SHA256, sum[:], sig) != nil {
			return c, errors.New("bad signature")
		}
	default:
		return c, errors.New("unsupported key")
	}
	if err := decodeSegment(parts[1], &c); err != nil {
		return c, err
	}
	t := now.Unix()
	switch {
	case c.Issuer != v.issuer:
		return c, errors.New("wrong issuer")
	case !audienceHas(c.Audience, v.audience):
		return c, errors.New("wrong audience")
	case c.Exp == 0 || t > c.Exp+leeway:
		return c, errors.New("expired")
	case c.Nbf != 0 && t+leeway < c.Nbf:
		return c, errors.New("not yet valid")
	case c.Client() == "":
		return c, errors.New("no client id")
	}
	return c, nil
}

func audienceHas(raw json.RawMessage, want string) bool {
	var one string
	if json.Unmarshal(raw, &one) == nil {
		return one == want
	}
	var many []string
	if json.Unmarshal(raw, &many) == nil {
		for _, a := range many {
			if a == want {
				return true
			}
		}
	}
	return false
}

func decodeSegment(s string, v any) error {
	b, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return err
	}
	return json.Unmarshal(b, v)
}

// key returns the key for kid, refreshing the JWKS at most every 30 s on a miss (key rotation).
func (v *JWTVerifier) key(kid string) (crypto.PublicKey, error) {
	v.mu.Lock()
	defer v.mu.Unlock()
	if k, ok := v.keys[kid]; ok {
		return k, nil
	}
	if time.Since(v.fetched) < 30*time.Second && v.keys != nil {
		return nil, errors.New("unknown key id")
	}
	resp, err := v.client.Get(v.jwksURL)
	if err != nil {
		return nil, fmt.Errorf("jwks: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	var set struct {
		Keys []struct {
			Kty, Crv, Kid, X, Y, N, E string
		} `json:"keys"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&set); err != nil {
		return nil, fmt.Errorf("jwks: %w", err)
	}
	keys := map[string]crypto.PublicKey{}
	for _, k := range set.Keys {
		switch {
		case k.Kty == "EC" && k.Crv == "P-256":
			x, ex := base64.RawURLEncoding.DecodeString(k.X)
			y, ey := base64.RawURLEncoding.DecodeString(k.Y)
			if ex != nil || ey != nil {
				continue
			}
			pk := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(x), Y: new(big.Int).SetBytes(y)}
			if !pk.IsOnCurve(pk.X, pk.Y) {
				continue
			}
			keys[k.Kid] = pk
		case k.Kty == "RSA":
			n, en := base64.RawURLEncoding.DecodeString(k.N)
			e, ee := base64.RawURLEncoding.DecodeString(k.E)
			if en != nil || ee != nil || len(n) < 256 {
				continue // under 2048 bits
			}
			keys[k.Kid] = &rsa.PublicKey{N: new(big.Int).SetBytes(n), E: int(new(big.Int).SetBytes(e).Int64())}
		}
	}
	v.keys, v.fetched = keys, time.Now()
	if k, ok := keys[kid]; ok {
		return k, nil
	}
	return nil, errors.New("unknown key id")
}
