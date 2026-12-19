package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

// DeviceProof authenticates the bank's app on the customer's phone (ADR-0020). Each request
// carries X-FacePal-App-Attestation: a compact JWS made with the device key the phone enrolled
// with, whose hardware attestation the FPID vault checked at enrolment:
//
//	header  {"alg":"ES256","typ":"facepal-device+jws","kid":"<RFC 7638 thumbprint>"}
//	payload {"tenant_id":"sbka","htm":"GET","htu":"/v1/payment-requests/rq_...","iat":1765360000,"jti":"<random>"}
//
// The proof is bound to the method and path and lives MaxAge either side of now, so a captured
// proof opens nothing else and not for long. Replays inside that window reach only the call it
// was made for, which is a read or an approval the trust engine accepts once.
type DeviceProof struct {
	Directory DeviceDirectory
	Now       func() time.Time
	MaxAge    time.Duration
}

// DeviceKey is what the FPID vault says about a device key (GET /internal/v1/devices/by-key/{kid}/public).
type DeviceKey struct {
	DeviceID string
	TenantID string
	Status   string
	Public   *ecdsa.PublicKey
}

// DeviceDirectory finds an enrolled key in the tenant's cell. ErrDeviceUnknown when no device holds it.
type DeviceDirectory interface {
	Lookup(ctx context.Context, tenant, keyID string) (*DeviceKey, error)
}

var ErrDeviceUnknown = errors.New("no device holds this key")

var keyIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)

func (d *DeviceProof) Verify(r *http.Request, token string) (string, string, error) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 || len(token) > 4096 {
		return "", "", errors.New("not a compact JWS")
	}
	var header struct {
		Alg  string   `json:"alg"`
		Typ  string   `json:"typ"`
		Kid  string   `json:"kid"`
		Crit []string `json:"crit"`
	}
	if err := decodeJSON(parts[0], &header); err != nil {
		return "", "", err
	}
	if header.Alg != "ES256" || header.Typ != "facepal-device+jws" || len(header.Crit) > 0 || !keyIDPattern.MatchString(header.Kid) {
		return "", "", errors.New("not a device proof")
	}
	var claims struct {
		TenantID string `json:"tenant_id"`
		Htm      string `json:"htm"`
		Htu      string `json:"htu"`
		Iat      int64  `json:"iat"`
		Jti      string `json:"jti"`
	}
	if err := decodeJSON(parts[1], &claims); err != nil {
		return "", "", err
	}
	if claims.Htm != r.Method || claims.Htu != r.URL.Path || claims.TenantID == "" || len(claims.Jti) < 16 {
		return "", "", errors.New("the proof is for another request")
	}
	maxAge := d.MaxAge
	if maxAge == 0 {
		maxAge = 2 * time.Minute
	}
	if age := d.Now().Sub(time.Unix(claims.Iat, 0)); age > maxAge || age < -maxAge {
		return "", "", errors.New("the proof is too old")
	}
	sig, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || len(sig) != 64 {
		return "", "", errors.New("the signature is not ES256")
	}
	// The directory's answer counts only once the signature verifies with the key it returned.
	dev, err := d.Directory.Lookup(r.Context(), claims.TenantID, header.Kid)
	if err != nil {
		return "", "", err
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	if !ecdsa.Verify(dev.Public, digest[:], new(big.Int).SetBytes(sig[:32]), new(big.Int).SetBytes(sig[32:])) {
		return "", "", errors.New("the signature does not verify")
	}
	if dev.TenantID != claims.TenantID {
		return "", "", errors.New("the key belongs to another bank")
	}
	if dev.Status != "ACTIVE" {
		return "", "", errors.New("the device is not active")
	}
	return dev.TenantID, dev.DeviceID, nil
}

func decodeJSON(part string, v any) error {
	raw, err := base64.RawURLEncoding.DecodeString(part)
	if err != nil {
		return errors.New("not base64url")
	}
	if err := json.Unmarshal(raw, v); err != nil {
		return errors.New("not JSON")
	}
	return nil
}

// HTTPDeviceDirectory asks the FPID vault of the tenant's cell. Answers are kept for TTL: a
// revoked device can still read a request for that long, but its approval is refused at once by
// the trust engine, which never caches (design 4.9).
type HTTPDeviceDirectory struct {
	Base   func(tenant string) (*url.URL, bool) // the tenant's FPID vault
	Client *http.Client
	// Server, with workload TLS (ADR-0052), names the vault that must answer for the tenant.
	Server func(tenant string) (workload.ID, error)
	TTL    time.Duration
	Now    func() time.Time

	mu    sync.Mutex
	cache map[string]cached
}

type cached struct {
	key *DeviceKey
	at  time.Time
}

func (h *HTTPDeviceDirectory) Lookup(ctx context.Context, tenant, keyID string) (*DeviceKey, error) {
	ck := tenant + "\x00" + keyID
	h.mu.Lock()
	if h.cache == nil {
		h.cache = map[string]cached{}
	}
	if c, ok := h.cache[ck]; ok && h.Now().Sub(c.at) < h.TTL {
		h.mu.Unlock()
		return c.key, nil
	}
	h.mu.Unlock()

	base, ok := h.Base(tenant)
	if !ok {
		return nil, ErrDeviceUnknown
	}
	u := base.JoinPath("internal", "v1", "devices", "by-key", keyID, "public")
	if h.Server != nil {
		id, err := h.Server(tenant)
		if err != nil {
			return nil, fmt.Errorf("device directory: %w", err)
		}
		ctx = workload.WithServer(ctx, id)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return nil, err
	}
	res, err := h.Client.Do(req)
	if err != nil {
		return nil, fmt.Errorf("device directory: %w", err)
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode == http.StatusNotFound {
		return nil, ErrDeviceUnknown
	}
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("device directory answered %d", res.StatusCode)
	}
	var body struct {
		DeviceID  string `json:"device_id"`
		TenantID  string `json:"tenant_id"`
		Status    string `json:"status"`
		PublicJWK struct {
			Kty, Crv, X, Y string
		} `json:"public_jwk"`
	}
	if err := json.NewDecoder(io.LimitReader(res.Body, 16<<10)).Decode(&body); err != nil {
		return nil, fmt.Errorf("device directory: %w", err)
	}
	pub, err := ecPublic(body.PublicJWK.Kty, body.PublicJWK.Crv, body.PublicJWK.X, body.PublicJWK.Y)
	if err != nil {
		return nil, err
	}
	key := &DeviceKey{DeviceID: body.DeviceID, TenantID: body.TenantID, Status: body.Status, Public: pub}
	h.mu.Lock()
	h.cache[ck] = cached{key, h.Now()}
	if len(h.cache) > 100_000 {
		h.cache = map[string]cached{ck: {key, h.Now()}}
	}
	h.mu.Unlock()
	return key, nil
}

func ecPublic(kty, crv, x, y string) (*ecdsa.PublicKey, error) {
	if kty != "EC" || crv != "P-256" {
		return nil, errors.New("not a P-256 key")
	}
	xb, err1 := base64.RawURLEncoding.DecodeString(x)
	yb, err2 := base64.RawURLEncoding.DecodeString(y)
	if err1 != nil || err2 != nil || len(xb) != 32 || len(yb) != 32 {
		return nil, errors.New("bad key coordinates")
	}
	pub := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(xb), Y: new(big.Int).SetBytes(yb)}
	if !pub.IsOnCurve(pub.X, pub.Y) { //nolint:staticcheck // the coordinates come from the vault; check anyway
		return nil, errors.New("the key is not on P-256")
	}
	return pub, nil
}
