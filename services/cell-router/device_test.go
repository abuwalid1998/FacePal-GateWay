package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type testDevice struct {
	key *ecdsa.PrivateKey
	kid string
}

func newTestDevice(t *testing.T) testDevice {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	// RFC 7638 thumbprint, as the vault computes it.
	jwk := `{"crv":"P-256","kty":"EC","x":"` + b64(k.X.FillBytes(make([]byte, 32))) + `","y":"` + b64(k.Y.FillBytes(make([]byte, 32))) + `"}`
	sum := sha256.Sum256([]byte(jwk))
	return testDevice{k, base64.RawURLEncoding.EncodeToString(sum[:])}
}

func (d testDevice) proof(t *testing.T, header, claims map[string]any) string {
	t.Helper()
	h, _ := json.Marshal(header)
	c, _ := json.Marshal(claims)
	input := base64.RawURLEncoding.EncodeToString(h) + "." + base64.RawURLEncoding.EncodeToString(c)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, d.key, digest[:])
	if err != nil {
		t.Fatal(err)
	}
	return input + "." + base64.RawURLEncoding.EncodeToString(append(r.FillBytes(make([]byte, 32)), s.FillBytes(make([]byte, 32))...))
}

func (d testDevice) standard(t *testing.T, tenant, method, path string, iat time.Time) string {
	return d.proof(t,
		map[string]any{"alg": "ES256", "typ": "facepal-device+jws", "kid": d.kid},
		map[string]any{"tenant_id": tenant, "htm": method, "htu": path, "iat": iat.Unix(), "jti": "0123456789abcdef0123"})
}

type mapDirectory map[string]*DeviceKey

func (m mapDirectory) Lookup(_ context.Context, tenant, kid string) (*DeviceKey, error) {
	if k, ok := m[kid]; ok {
		return k, nil
	}
	return nil, ErrDeviceUnknown
}

func TestDeviceProofs(t *testing.T) {
	now := time.Unix(1765360000, 0)
	dev := newTestDevice(t)
	other := newTestDevice(t)
	revoked := newTestDevice(t)
	dir := mapDirectory{
		dev.kid:     {DeviceID: "dev_1", TenantID: "sbka", Status: "ACTIVE", Public: &dev.key.PublicKey},
		revoked.kid: {DeviceID: "dev_2", TenantID: "sbka", Status: "REVOKED", Public: &revoked.key.PublicKey},
		// A directory entry whose key is not the signer's: the signature must still fail.
		other.kid: {DeviceID: "dev_3", TenantID: "sbka", Status: "ACTIVE", Public: &dev.key.PublicKey},
	}
	v := &DeviceProof{Directory: dir, Now: func() time.Time { return now }}
	path := "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	req := httptest.NewRequest("GET", path, nil)

	tenant, install, err := v.Verify(req, dev.standard(t, "sbka", "GET", path, now))
	if err != nil || tenant != "sbka" || install != "dev_1" {
		t.Fatalf("good proof: %v %q %q", err, tenant, install)
	}
	if _, _, err := v.Verify(req, dev.standard(t, "sbka", "GET", path, now.Add(-90*time.Second))); err != nil {
		t.Fatalf("a proof within its life: %v", err)
	}

	bad := map[string]string{
		"another path":          dev.standard(t, "sbka", "GET", path+"/approval", now),
		"another method":        dev.standard(t, "sbka", "POST", path, now),
		"too old":               dev.standard(t, "sbka", "GET", path, now.Add(-3*time.Minute)),
		"from the future":       dev.standard(t, "sbka", "GET", path, now.Add(3*time.Minute)),
		"another bank":          dev.standard(t, "sbkb", "GET", path, now),
		"revoked device":        revoked.standard(t, "sbka", "GET", path, now),
		"unknown device":        newTestDevice(t).standard(t, "sbka", "GET", path, now),
		"signed by another key": other.standard(t, "sbka", "GET", path, now),
		"approval type": dev.proof(t, map[string]any{"alg": "ES256", "typ": "facepal-approval+jws", "kid": dev.kid},
			map[string]any{"tenant_id": "sbka", "htm": "GET", "htu": path, "iat": now.Unix(), "jti": "0123456789abcdef0123"}),
		"crit header": dev.proof(t, map[string]any{"alg": "ES256", "typ": "facepal-device+jws", "kid": dev.kid, "crit": []string{"b64"}},
			map[string]any{"tenant_id": "sbka", "htm": "GET", "htu": path, "iat": now.Unix(), "jti": "0123456789abcdef0123"}),
		"short jti": dev.proof(t, map[string]any{"alg": "ES256", "typ": "facepal-device+jws", "kid": dev.kid},
			map[string]any{"tenant_id": "sbka", "htm": "GET", "htu": path, "iat": now.Unix(), "jti": "1"}),
		"not a JWS":     "stub.sbka.device1",
		"none":          "eyJhbGciOiJub25lIn0.e30.",
		"tampered body": strings.Replace(dev.standard(t, "sbka", "GET", path, now), ".", ".e30", 1),
	}
	for name, token := range bad {
		if _, _, err := v.Verify(req, token); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestHTTPDeviceDirectory(t *testing.T) {
	dev := newTestDevice(t)
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.URL.Path != "/internal/v1/devices/by-key/"+dev.kid+"/public" {
			http.NotFound(w, r)
			return
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"device_id": "dev_1", "key_id": dev.kid, "tenant_id": "sbka", "status": "ACTIVE",
			"public_jwk": map[string]string{"kty": "EC", "crv": "P-256",
				"x": b64(dev.key.X.FillBytes(make([]byte, 32))), "y": b64(dev.key.Y.FillBytes(make([]byte, 32)))},
		})
	}))
	defer srv.Close()
	base, _ := url.Parse(srv.URL)
	now := time.Unix(1765360000, 0)
	d := &HTTPDeviceDirectory{
		Base:   func(tenant string) (*url.URL, bool) { return base, tenant == "sbka" },
		Client: srv.Client(), TTL: 10 * time.Second, Now: func() time.Time { return now },
	}
	k, err := d.Lookup(context.Background(), "sbka", dev.kid)
	if err != nil || k.DeviceID != "dev_1" || !k.Public.Equal(&dev.key.PublicKey) {
		t.Fatalf("lookup: %v %+v", err, k)
	}
	_, _ = d.Lookup(context.Background(), "sbka", dev.kid)
	if calls.Load() != 1 {
		t.Fatalf("the second lookup within the TTL should be cached; %d calls", calls.Load())
	}
	now = now.Add(11 * time.Second)
	_, _ = d.Lookup(context.Background(), "sbka", dev.kid)
	if calls.Load() != 2 {
		t.Fatalf("an expired entry should be fetched again; %d calls", calls.Load())
	}
	if _, err := d.Lookup(context.Background(), "sbka", newTestDevice(t).kid); err != ErrDeviceUnknown {
		t.Fatalf("unknown key: %v", err)
	}
	if _, err := d.Lookup(context.Background(), "nosuchbank", dev.kid); err != ErrDeviceUnknown {
		t.Fatalf("unknown bank: %v", err)
	}
}

func TestAttestationModes(t *testing.T) {
	cells := map[string]*url.URL{"cell-01": {Scheme: "http", Host: "cell-01"}}
	if a, _ := attestation("stub", nil, cells, "", "", nil); a != (StubAttestation{}) {
		t.Fatal("stub mode")
	}
	if a, _ := attestation("", nil, cells, "", "", nil); a != (RefuseAttestation{}) {
		t.Fatal("no directory means every phone is refused")
	}
	if a, _ := attestation("device", nil, cells, "{service}.{cell}.svc:8080", "", nil); a == nil {
		t.Fatal("device mode from SERVICE_HOST")
	} else if _, ok := a.(*DeviceProof); !ok {
		t.Fatalf("device mode gave %T", a)
	}
	if _, err := attestation("trust-me", nil, cells, "", "", nil); err == nil {
		t.Fatal("unknown mode accepted")
	}
}
