//go:build e2e

package e2e

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// edgeClient is the phone's HTTPS client to the edge: server certificate checked against the
// test CA, no client certificate (the phone has none; it signs each request instead).
type edgeClient struct {
	url    string
	client *http.Client
}

func newEdgeClient(t *testing.T) *edgeClient {
	t.Helper()
	url := os.Getenv("E2E_EDGE_URL")
	if url == "" {
		t.Skip("no edge in this run")
	}
	ca, err := os.ReadFile(filepath.Join(os.Getenv("E2E_PKI"), "ca.crt"))
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	pool.AppendCertsFromPEM(ca)
	return &edgeClient{url, &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{
		TLSClientConfig: &tls.Config{RootCAs: pool, MinVersion: tls.VersionTLS12}}}}
}

// deviceProof is what the SDK puts in X-FacePal-App-Attestation (ADR-0020).
func (p *phone) deviceProof(tenant, method, path string) string {
	header, _ := json.Marshal(map[string]string{"alg": "ES256", "typ": "facepal-device+jws", "kid": p.keyID})
	jti := make([]byte, 16)
	_, _ = rand.Read(jti)
	body, _ := json.Marshal(map[string]any{"tenant_id": tenant, "htm": method, "htu": path, "iat": time.Now().Unix(), "jti": b64.EncodeToString(jti)})
	input := b64.EncodeToString(header) + "." + b64.EncodeToString(body)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, p.key, digest[:])
	if err != nil {
		p.t.Fatal(err)
	}
	return input + "." + b64.EncodeToString(append(pad32(r), pad32(s)...))
}

// call reaches payment-request directly as the payer's cell would, or through the edge.
func (p *phone) call(method, path string, body any, want int, out any) {
	p.t.Helper()
	if p.edge == nil {
		call(p.t, method, paymentRequestURL+path, payerBank, body, want, out)
		return
	}
	p.edgeCall(p.deviceProof(payerBank, method, path), method, path, body, want, out)
}

func (p *phone) edgeCall(proof, method, path string, body any, want int, out any) {
	p.t.Helper()
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, _ := http.NewRequest(method, p.edge.url+path, rdr)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("X-FacePal-App-Attestation", proof)
	// A tenant header from outside must be ignored: the router sets its own.
	req.Header.Set("X-FacePal-Tenant", "sbkc")
	if method != "GET" {
		keys++
		req.Header.Set("Idempotency-Key", fmt.Sprintf("e2e-phone-%d-%d", time.Now().UnixNano(), keys))
	}
	resp, err := p.edge.client.Do(req)
	if err != nil {
		p.t.Fatalf("%s %s: %v", method, path, err)
	}
	defer func() { _ = resp.Body.Close() }()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != want {
		p.t.Fatalf("%s %s through the edge: %d, want %d: %s", method, path, resp.StatusCode, want, raw)
	}
	if out != nil && len(raw) > 0 {
		if err := json.Unmarshal(raw, out); err != nil {
			p.t.Fatal(err)
		}
	}
}

// TestThePhoneSignsInAtTheEdgeWithItsDeviceKey: the phone reads its bank's signed settings, then
// reads and approves a request through the real cell router, which checks each call's device
// proof against the FPID vault. A proof for another call, or from a revoked device, is refused.
func TestThePhoneSignsInAtTheEdgeWithItsDeviceKey(t *testing.T) {
	edge := newEdgeClient(t)
	ph := newPhone(t)
	ph.enrol()
	ph.edge = edge

	var settings struct {
		JWS string `json:"settings_jws"`
	}
	ph.edgeCall("", "GET", "/v1/sdk-settings/"+payerBank, nil, 200, &settings)
	if len(settings.JWS) < 100 {
		t.Fatalf("settings: %q", settings.JWS)
	}

	requestID, paymentID := posRequest(t, "9.75")
	path := "/v1/payment-requests/" + requestID
	// Before the device is known (another key), and with a proof made for another path.
	stranger := newPhone(t)
	ph.edgeCall(stranger.deviceProof(payerBank, "GET", path), "GET", path, nil, 401, nil)
	ph.edgeCall(ph.deviceProof(payerBank, "GET", path+"/approval"), "GET", path, nil, 401, nil)

	ph.approve(requestID, 202)
	waitFor(t, paymentID, "CREDITED", 30*time.Second)

	url, tenant := toFPIDVault("/v1/devices/" + ph.deviceID + "/revocations")
	call(t, "POST", url, tenant, map[string]any{"reason": "customer_request"}, 200, nil)
	// The router may hold the device for its cache TTL (10 s); after that it is refused.
	deadline := time.Now().Add(15 * time.Second)
	for {
		req, _ := http.NewRequest("GET", edge.url+path, nil)
		req.Header.Set("X-FacePal-App-Attestation", ph.deviceProof(payerBank, "GET", path))
		resp, err := edge.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode == 401 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("a revoked device still reads requests: %d", resp.StatusCode)
		}
		time.Sleep(500 * time.Millisecond)
	}
	fmt.Println("the phone signed in at the edge with its device key; a revoked key was refused")
}
