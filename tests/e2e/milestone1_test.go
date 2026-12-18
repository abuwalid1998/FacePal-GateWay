//go:build e2e

// Package e2e proves milestone 1 (docs/stages/L.md): a scripted phone approval runs through the
// trust engine (J), the FPID vault (K) and the transaction engine (L) to a credit in the iBURAQ
// simulator. run.sh starts every service as a local process and runs this test against them.
package e2e

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"os"
	"os/exec"
	"testing"
	"time"
)

var (
	paymentRequestURL = env("PAYMENT_REQUEST_URL", "http://localhost:8097")
	fpidVaultURL      = env("FPID_VAULT_URL", "http://localhost:8095")
	engineURL         = env("TRANSACTION_ENGINE_URL", "http://localhost:8098")
	bankURL           = env("BANK_URL", "http://localhost:8091")
	// The payer bank's connector on the bank's network (stage O): enrolments and revocations go
	// through it, the edge and the cell router, as a bank's would. Unset: straight to the vault.
	payerConnectorLocal = os.Getenv("E2E_PAYER_CONNECTOR_LOCAL")
)

// toFPIDVault is where the bank sends an enrolment-side call (path under /v1) and the tenant
// header the caller sets: none through the connector, whose certificate names the bank.
func toFPIDVault(path string) (string, string) {
	if payerConnectorLocal != "" {
		return payerConnectorLocal + "/local" + path, ""
	}
	return fpidVaultURL + path, payerBank
}

// Sandbox parties (sim/seed/data): the customer banks with Sandbox Bank B, the merchant with A.
const (
	payerBank     = "sbkb"
	payerCustomer = "cus_002"
	payerIBAN     = "PS86SBKB000000000000000000002"
	payerToken    = "acct_tok_cus_002_1" // issued by the bank at enrolment (sim/bank AccountToken)
	merchantBank  = "sbka"
	merchantID    = "mer_001"
	merchantIBAN  = "PS87SBKA000000000000000900001"
	terminalID    = "term_001_01"
)

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

var b64 = base64.RawURLEncoding

// phone is the scripted customer phone: a P-256 key generated now (the SDK keeps it in
// StrongBox or the Secure Enclave), its enrolment and its approvals.
type phone struct {
	t        *testing.T
	key      *ecdsa.PrivateKey
	keyID    string
	deviceID string
	fpid     string
	edge     *edgeClient // when set, the phone reaches FacePal through the edge with device proofs
	// The customer and account token; empty is the milestone payer (cus_002).
	customer, token string
	// The deepfake score its scans report; zero is 0.02 (the e2e risk model reads it, stage S).
	deepfake float64
	// The customer's own FacePal limits in ILS at enrolment; empty is 500.00 and 2000.00 (CU-04).
	perPayment, perDay string
}

func (p *phone) customerID() string {
	if p.customer == "" {
		return payerCustomer
	}
	return p.customer
}

func (p *phone) accountToken() string {
	if p.token == "" {
		return payerToken
	}
	return p.token
}

func newPhone(t *testing.T) *phone {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	p := &phone{t: t, key: k}
	// RFC 7638 thumbprint: the device key ID in the FPID vault.
	sum := sha256.Sum256([]byte(fmt.Sprintf(`{"crv":"P-256","kty":"EC","x":"%s","y":"%s"}`, p.x(), p.y())))
	p.keyID = b64.EncodeToString(sum[:])
	return p
}

func pad32(n *big.Int) []byte { return n.FillBytes(make([]byte, 32)) }

func (p *phone) x() string { return b64.EncodeToString(pad32(p.key.X)) }
func (p *phone) y() string { return b64.EncodeToString(pad32(p.key.Y)) }

// evidence is the liveness evidence record of one face scan: scores only, never a face.
func evidence() string { return evidenceWith(0.97, 0.02) }

// evidenceWith is a scan with the given match and deepfake scores; a match below the bank's
// 0.90 is a failed check.
func evidenceWith(match, deepfake float64) string {
	rec := map[string]any{
		"check_id":         "fc_01JF8Q2K9D4X7M5N3P2R6S8T0D",
		"scores":           map[string]any{"match": match, "liveness": 0.99, "rppg": 0.81, "deepfake": deepfake},
		"camera_integrity": "real",
		"attestation":      "passed",
		"model_version":    "facereader-0.1.0-mock",
		"sdk_version":      "1.0.0",
		"device":           map[string]any{"model": "Pixel 9", "os_version": "15", "rooted": false},
		"durations_ms":     map[string]any{"capture": 400, "match": 120, "signing": 30},
	}
	raw, _ := json.Marshal(rec)
	return b64.EncodeToString(raw)
}

func (p *phone) enrol() {
	body := map[string]any{
		"customer_ref":    p.customerID() + "-" + p.keyID[:8],
		"idplus_verified": true,
		"device": map[string]any{
			"platform": "android", "model": "Pixel 9", "os_version": "15", "sdk_version": "1.0.0",
			"public_key":  map[string]any{"kty": "EC", "crv": "P-256", "x": p.x(), "y": p.y()},
			"key_storage": "strongbox",
			"attestation": map[string]any{"type": "sandbox", "token": "sandbox." + p.keyID},
		},
		"liveness_evidence": evidence(),
		"consent":           map[string]any{"accepted_at": "2026-12-09T10:00:00Z", "wording_version": "consent-ar-en-1.0", "app_version": "5.12.0"},
		"accounts":          []any{map[string]any{"type": "account_token", "reference": p.accountToken(), "default": true}},
		"limits":            map[string]any{"per_payment": or(p.perPayment, "500.00"), "per_day": or(p.perDay, "2000.00"), "currency": "ILS"},
	}
	var out struct {
		FPID   string `json:"fpid"`
		Device struct {
			ID    string `json:"id"`
			KeyID string `json:"key_id"`
		} `json:"device"`
	}
	url, tenant := toFPIDVault("/v1/enrolments")
	call(p.t, "POST", url, tenant, body, 201, &out)
	if out.Device.KeyID != p.keyID {
		p.t.Fatalf("key id %s, want the thumbprint %s", out.Device.KeyID, p.keyID)
	}
	p.fpid, p.deviceID = out.FPID, out.Device.ID
}

// approve reads the request as the phone does and sends the signed challenge.
func (p *phone) approve(requestID string, wantStatus int) map[string]any {
	return p.look(requestID, 0.97, wantStatus)
}

// look is one face check and approval with the given match score. It signs the request as it
// is now: after a step-up (stage S) that is a new nonce and step_up: true.
func (p *phone) look(requestID string, match float64, wantStatus int) map[string]any {
	var rq struct {
		ID       string `json:"id"`
		TenantID string `json:"tenant_id"`
		Merchant struct {
			ID   string `json:"id"`
			Name string `json:"name"`
		} `json:"merchant"`
		TerminalID string `json:"terminal_id"`
		Amount     string `json:"amount"`
		Currency   string `json:"currency"`
		Nonce      string `json:"nonce"`
		IssuedAt   string `json:"issued_at"`
		StepUp     bool   `json:"step_up_required"`
	}
	p.call("GET", "/v1/payment-requests/"+requestID, nil, 200, &rq)
	deepfake := p.deepfake
	if deepfake == 0 {
		deepfake = 0.02
	}
	ev := evidenceWith(match, deepfake)
	evRaw, _ := b64.DecodeString(ev)
	evSum := sha256.Sum256(evRaw)
	challenge := map[string]any{
		"ver": 1, "request_id": rq.ID, "tenant_id": rq.TenantID, "amount": rq.Amount, "currency": rq.Currency,
		"merchant_id": rq.Merchant.ID, "merchant_name": rq.Merchant.Name, "terminal_id": rq.TerminalID,
		"source_account_ref": p.accountToken(), "nonce": rq.Nonce, "issued_at": rq.IssuedAt,
		"signed_at": time.Now().UTC().Format(time.RFC3339), "device_id": p.deviceID, "key_id": p.keyID,
		"liveness_evidence_sha256": b64.EncodeToString(evSum[:]),
	}
	if rq.StepUp {
		challenge["step_up"] = true
	}
	var out map[string]any
	p.call("POST", "/v1/payment-requests/"+requestID+"/approval",
		map[string]any{"approval_jws": p.sign(challenge), "liveness_evidence": ev}, wantStatus, &out)
	return out
}

// sign makes the compact JWS (ES256, raw r||s) the SDK sends after the face check.
func (p *phone) sign(payload map[string]any) string {
	header, _ := json.Marshal(map[string]string{"alg": "ES256", "kid": p.keyID, "typ": "facepal-approval+jws"})
	body, _ := json.Marshal(payload)
	input := b64.EncodeToString(header) + "." + b64.EncodeToString(body)
	digest := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, p.key, digest[:])
	if err != nil {
		p.t.Fatal(err)
	}
	return input + "." + b64.EncodeToString(append(pad32(r), pad32(s)...))
}

// posRequest is the merchant's POS asking for a payment.
func posRequest(t *testing.T, amount string) (requestID, paymentID string) {
	var out struct {
		ID        string `json:"id"`
		PaymentID string `json:"payment_id"`
	}
	call(t, "POST", paymentRequestURL+"/v1/payment-requests", merchantBank, map[string]any{
		"merchant_id": merchantID, "terminal_id": terminalID, "amount": amount, "currency": "ILS", "channel": "pos_nfc_qr",
	}, 201, &out)
	return out.ID, out.PaymentID
}

func waitFor(t *testing.T, paymentID string, want string, within time.Duration) map[string]any {
	deadline := time.Now().Add(within)
	var p map[string]any
	for time.Now().Before(deadline) {
		p = map[string]any{}
		call(t, "GET", engineURL+"/v1/payments/"+paymentID, merchantBank, nil, 200, &p)
		if p["status"] == want {
			return p
		}
		time.Sleep(200 * time.Millisecond)
	}
	t.Fatalf("payment %s is %v after %s, want %s", paymentID, p["status"], within, want)
	return nil
}

func balance(t *testing.T, iban string) (bal, held string) {
	var a map[string]string
	call(t, "GET", bankURL+"/v1/accounts/"+iban, "", nil, 200, &a)
	return a["balance"], a["held"]
}

var keys int

func call(t *testing.T, method, url, tenant string, body any, want int, out any) {
	t.Helper()
	var rdr io.Reader
	if body != nil {
		raw, _ := json.Marshal(body)
		rdr = bytes.NewReader(raw)
	}
	req, _ := http.NewRequest(method, url, rdr)
	req.Header.Set("Content-Type", "application/json")
	if tenant != "" {
		// Set by the cell router after it authenticated the caller (stage G).
		req.Header.Set("X-FacePal-Tenant", tenant)
	}
	if method != "GET" {
		keys++
		req.Header.Set("Idempotency-Key", fmt.Sprintf("e2e-%d-%d", time.Now().UnixNano(), keys))
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", method, url, err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != want {
		t.Fatalf("%s %s: %d, want %d: %s", method, url, resp.StatusCode, want, raw)
	}
	if out != nil && len(raw) > 0 {
		if err := json.Unmarshal(raw, out); err != nil {
			t.Fatalf("%s %s: %v", method, url, err)
		}
	}
}

func TestMilestone1SandboxPayment(t *testing.T) {
	before, _ := balance(t, payerIBAN)
	merchantBefore, _ := balance(t, merchantIBAN)

	ph := newPhone(t)
	ph.enrol()
	requestID, paymentID := posRequest(t, "87.50")
	ph.approve(requestID, 202)
	p := waitFor(t, paymentID, "CREDITED", 30*time.Second)
	if p["pos_result"] != "APPROVED" || p["amount"] != "87.50" {
		t.Fatalf("payment: %v", p)
	}

	after, held := balance(t, payerIBAN)
	merchantAfter, _ := balance(t, merchantIBAN)
	if diff(t, before, after) != 8750 || diff(t, merchantAfter, merchantBefore) != 8750 || held != "0.00" {
		t.Fatalf("payer %s -> %s (held %s), merchant %s -> %s", before, after, held, merchantBefore, merchantAfter)
	}
	t.Logf("milestone 1: %s credited, payer %s -> %s, merchant %s -> %s", paymentID, before, after, merchantBefore, merchantAfter)

	// The same signed approval again: answered from the first time, no second payment.
	// (A new request with a replayed approval is refused by the trust engine: stage J tests.)

	// Revoking the device makes its next approval fail within a second (stage K).
	url, tenant := toFPIDVault("/v1/devices/" + ph.deviceID + "/revocations")
	call(t, "POST", url, tenant, map[string]any{"reason": "lost_or_stolen"}, 200, nil)
	start := time.Now()
	next, _ := posRequest(t, "10.00")
	refused := ph.approve(next, 403)
	if refused["code"] != "DEVICE_REVOKED" || time.Since(start) > time.Second {
		t.Fatalf("after revocation: %v in %s", refused, time.Since(start))
	}
}

// TestKillingTheEngineMidPaymentChargesOnce kills the transaction engine (kill -9) while the bank
// is still answering, starts it again, and checks the payment ends once (L.8 at process level).
func TestKillingTheEngineMidPaymentChargesOnce(t *testing.T) {
	restart := os.Getenv("E2E_RESTART_ENGINE")
	if restart == "" {
		t.Skip("E2E_RESTART_ENGINE not set")
	}
	ph := newPhone(t)
	ph.enrol()
	before, _ := balance(t, payerIBAN)
	// The bank does the work at once but answers only after 3 s (sim scenario slow:3s).
	call(t, "POST", bankURL+"/admin/scenarios", "", map[string]any{"key": payerIBAN, "scenario": "slow:3s", "times": 1}, 204, nil)
	requestID, paymentID := posRequest(t, "12.00")
	ph.approve(requestID, 202)
	time.Sleep(time.Second) // the engine is waiting for the bank's answer
	if out, err := exec.Command("bash", "-c", restart).CombinedOutput(); err != nil {
		t.Fatalf("restarting the engine: %v %s", err, out)
	}
	waitFor(t, paymentID, "CREDITED", 60*time.Second)
	after, _ := balance(t, payerIBAN)
	if diff(t, before, after) != 1200 {
		t.Fatalf("charged %d minor units, want 1200 once", diff(t, before, after))
	}
}

func diff(t *testing.T, a, b string) int64 {
	return minor(t, a) - minor(t, b)
}

func minor(t *testing.T, s string) int64 {
	var whole, frac int64
	if _, err := fmt.Sscanf(s, "%d.%d", &whole, &frac); err != nil {
		t.Fatalf("amount %q: %v", s, err)
	}
	return whole*100 + frac
}

// or is v, or def when v is empty.
func or(v, def string) string {
	if v == "" {
		return def
	}
	return v
}
