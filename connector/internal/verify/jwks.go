package verify

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"sync"
	"time"
)

// JWKS holds FacePal's public keys, fetched from the gateway and refreshed every Refresh. A kid
// it does not know triggers one fetch at most every MinRefetch, so forged kids cannot make the
// connector hammer the gateway. Only P-256 signing keys for ES256 are kept.
type JWKS struct {
	URL        string
	Client     *http.Client
	Refresh    time.Duration
	MinRefetch time.Duration
	Now        func() time.Time

	mu      sync.Mutex
	keys    map[string]*ecdsa.PublicKey
	fetched time.Time
	tried   time.Time
}

func NewJWKS(url string, client *http.Client) *JWKS {
	return &JWKS{URL: url, Client: client, Refresh: 10 * time.Minute, MinRefetch: 30 * time.Second, Now: time.Now}
}

// Key returns the key for kid, fetching the set if it is stale or does not hold kid.
func (j *JWKS) Key(ctx context.Context, kid string) (*ecdsa.PublicKey, error) {
	j.mu.Lock()
	defer j.mu.Unlock()
	now := j.Now()
	k, ok := j.keys[kid]
	stale := now.Sub(j.fetched) > j.Refresh
	if (ok && !stale) || now.Sub(j.tried) < j.MinRefetch {
		if ok {
			return k, nil
		}
		return nil, errUnknownKey
	}
	j.tried = now
	keys, err := j.fetch(ctx)
	if err != nil {
		if ok {
			return k, nil // keep using a known key while the gateway is away
		}
		return nil, fmt.Errorf("JWKS: %w", err)
	}
	j.keys, j.fetched = keys, now
	if k, ok := keys[kid]; ok {
		return k, nil
	}
	return nil, errUnknownKey
}

var errUnknownKey = errors.New("unknown signing key")

func (j *JWKS) fetch(ctx context.Context) (map[string]*ecdsa.PublicKey, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, j.URL, nil)
	if err != nil {
		return nil, err
	}
	resp, err := j.Client.Do(req)
	if err != nil {
		return nil, err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("status %d", resp.StatusCode)
	}
	var set struct {
		Keys []struct {
			Kty, Crv, Kid, Use, Alg, X, Y string
			D                             string `json:"d"`
		} `json:"keys"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 256<<10)).Decode(&set); err != nil {
		return nil, err
	}
	out := map[string]*ecdsa.PublicKey{}
	for _, k := range set.Keys {
		if k.Kty != "EC" || k.Crv != "P-256" || k.D != "" || !kidForm.MatchString(k.Kid) ||
			(k.Use != "" && k.Use != "sig") || (k.Alg != "" && k.Alg != "ES256") {
			continue
		}
		x, err1 := base64.RawURLEncoding.DecodeString(k.X)
		y, err2 := base64.RawURLEncoding.DecodeString(k.Y)
		if err1 != nil || err2 != nil || len(x) != 32 || len(y) != 32 {
			continue
		}
		pk := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(x), Y: new(big.Int).SetBytes(y)}
		if !pk.IsOnCurve(pk.X, pk.Y) {
			continue
		}
		out[k.Kid] = pk
	}
	if len(out) == 0 {
		return nil, errors.New("no usable keys")
	}
	return out, nil
}
