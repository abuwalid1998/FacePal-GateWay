package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

// harness: three tenants over two cells, real contracts, a JWKS server with a key generated
// at test time, and fake cells that record what reaches them.
type harness struct {
	t      *testing.T
	router http.Handler
	key    *ecdsa.PrivateKey
	issuer string
	now    time.Time
	mu     sync.Mutex
	seen   map[string][]*http.Request // cell -> requests
}

func newHarness(t *testing.T, mutate ...func(*Config)) *harness {
	t.Helper()
	h := &harness{t: t, now: time.Unix(1765000000, 0), seen: map[string][]*http.Request{}}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	h.key = key
	jwks := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{{
			"kty": "EC", "crv": "P-256", "kid": "test-key", "alg": "ES256", "use": "sig",
			"x": b64(key.X.FillBytes(make([]byte, 32))), "y": b64(key.Y.FillBytes(make([]byte, 32))),
		}}})
	}))
	t.Cleanup(jwks.Close)
	h.issuer = "https://auth.sandbox.facepal.test/realms/facepal-clients"

	cells := map[string]*url.URL{}
	for _, c := range []string{"cell-01", "cell-02"} {
		cell := c
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			h.mu.Lock()
			h.seen[cell] = append(h.seen[cell], r.Clone(r.Context()))
			h.mu.Unlock()
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"cell":"` + cell + `"}`))
		}))
		t.Cleanup(srv.Close)
		cells[cell], _ = url.Parse(srv.URL)
	}

	ts, err := tenants.Load(writeTenants(t))
	if err != nil {
		t.Fatal(err)
	}
	specs, err := LoadSpecs("../../contracts/openapi")
	if err != nil {
		t.Fatal(err)
	}
	cfg := Config{
		Tenants:     ts,
		Specs:       specs,
		Cells:       cells,
		JWT:         NewJWTVerifier(jwks.URL, h.issuer, "facepal-api"),
		Attestation: StubAttestation{},
		Now:         func() time.Time { return h.now },
	}
	for _, m := range mutate {
		m(&cfg)
	}
	h.router, err = NewRouter(cfg)
	if err != nil {
		t.Fatal(err)
	}
	return h
}

func writeTenants(t *testing.T) string {
	dir := t.TempDir()
	files := map[string]string{
		"sbka.yaml": "id: sbka\ncell: cell-01\nrate_limits: {per_second: 1, burst: 3}\nclients:\n  mtls_subjects: [\"CN=connector.sbka.sandbox.facepal.test\"]\n  oauth_client_ids: [sbka-dashboard, sbka-connector, sbka-pilot-reports]\noperations:\n  reports_client_id: sbka-pilot-reports\n",
		"sbkc.yaml": "id: sbkc\ncell: cell-02\nrate_limits: {per_second: 50, burst: 100}\nclients:\n  oauth_client_ids: [sbkc-dashboard]\n",
		"sbkx.yaml": "id: sbkx\ncell: cell-01\nsuspended: true\nrate_limits: {per_second: 50, burst: 100}\nclients:\n  oauth_client_ids: [sbkx-dashboard]\n",
	}
	for n, b := range files {
		if err := os.WriteFile(filepath.Join(dir, n), []byte(b), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return dir
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func (h *harness) token(claims map[string]any) string {
	base := map[string]any{
		"iss": h.issuer, "aud": "facepal-api", "azp": "sbka-dashboard",
		"iat": h.now.Unix(), "nbf": h.now.Unix() - 1, "exp": h.now.Add(5 * time.Minute).Unix(),
	}
	for k, v := range claims {
		if v == nil {
			delete(base, k)
		} else {
			base[k] = v
		}
	}
	return h.sign(map[string]any{"alg": "ES256", "kid": "test-key", "typ": "JWT"}, base)
}

func (h *harness) sign(header, claims map[string]any) string {
	hb, _ := json.Marshal(header)
	cb, _ := json.Marshal(claims)
	input := b64(hb) + "." + b64(cb)
	sum := sha256.Sum256([]byte(input))
	r, s, err := ecdsa.Sign(rand.Reader, h.key, sum[:])
	if err != nil {
		h.t.Fatal(err)
	}
	sig := append(r.FillBytes(make([]byte, 32)), s.FillBytes(make([]byte, 32))...)
	return input + "." + b64(sig)
}

type call struct {
	api, method, path string
	headers           map[string]string
}

func (h *harness) do(c call) *httptest.ResponseRecorder {
	req := httptest.NewRequest(c.method, c.path, strings.NewReader("{}"))
	req.Header.Set("X-FacePal-API", c.api)
	if c.method == http.MethodPost || c.method == http.MethodDelete {
		req.Header.Set("Idempotency-Key", "test-"+strconv.FormatInt(time.Now().UnixNano(), 10))
	}
	for k, v := range c.headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.router.ServeHTTP(rec, req)
	return rec
}

func (h *harness) bearer(claims map[string]any) map[string]string {
	return map[string]string{"Authorization": "Bearer " + h.token(claims)}
}

func problemCode(t *testing.T, rec *httptest.ResponseRecorder) string {
	t.Helper()
	var p struct {
		Code string `json:"code"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &p)
	return p.Code
}

func TestRefusals(t *testing.T) {
	h := newHarness(t)
	other, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	forged := func() string {
		real := h.key
		h.key = other
		defer func() { h.key = real }()
		return h.token(nil)
	}()
	noneAlg := b64([]byte(`{"alg":"none","typ":"JWT"}`)) + "." + b64([]byte(`{"iss":"`+h.issuer+`","aud":"facepal-api","azp":"sbka-dashboard","exp":9999999999}`)) + "."
	cases := []struct {
		name   string
		call   call
		status int
		code   string
	}{
		{"no credentials", call{"gateway-v1", "GET", "/v1/payments", nil}, 401, "UNAUTHENTICATED"},
		{"the pilot reports client outside gateway-v1", call{"payment-v1", "GET", "/v1/payment-requests/prq_01JF8Q2K9D4X7M5N3P2R6S8T0A", h.bearer(map[string]any{"azp": "sbka-pilot-reports"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"malformed bearer", call{"gateway-v1", "GET", "/v1/payments", map[string]string{"Authorization": "Bearer abc"}}, 401, "TOKEN_INVALID"},
		{"signature from another key", call{"gateway-v1", "GET", "/v1/payments", map[string]string{"Authorization": "Bearer " + forged}}, 401, "TOKEN_INVALID"},
		{"alg none", call{"gateway-v1", "GET", "/v1/payments", map[string]string{"Authorization": "Bearer " + noneAlg}}, 401, "TOKEN_INVALID"},
		{"expired token", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"exp": h.now.Add(-2 * time.Minute).Unix()})}, 401, "TOKEN_INVALID"},
		{"token not yet valid", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"nbf": h.now.Add(time.Minute).Unix()})}, 401, "TOKEN_INVALID"},
		{"wrong audience", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"aud": "someone-else"})}, 401, "TOKEN_INVALID"},
		{"wrong issuer", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"iss": "https://evil.test"})}, 401, "TOKEN_INVALID"},
		{"client of no tenant", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"azp": "stranger"})}, 403, "CLIENT_UNKNOWN"},
		{"suspended tenant", call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"azp": "sbkx-dashboard"})}, 403, "TENANT_SUSPENDED"},
		{"unknown certificate", call{"payment-v1", "POST", "/v1/payment-requests", map[string]string{"X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.evil.test"`}}, 403, "CERTIFICATE_UNKNOWN"},
		{"path not in the contract", call{"gateway-v1", "GET", "/v1/admin/secrets", h.bearer(nil)}, 404, "ROUTE_UNKNOWN"},
		{"method not in the contract", call{"gateway-v1", "DELETE", "/v1/payments", h.bearer(nil)}, 405, "METHOD_NOT_ALLOWED"},
		{"no API named", call{"", "GET", "/v1/payments", h.bearer(nil)}, 404, "ROUTE_UNKNOWN"},
		{"approval with a bank token", call{"payment-v1", "POST", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A/approval", h.bearer(map[string]any{"azp": "sbka-connector"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"bank result with a bank token", call{"payment-v1", "POST", "/v1/bank-results", h.bearer(map[string]any{"azp": "sbka-connector"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"bank result from a phone", call{"payment-v1", "POST", "/v1/bank-results", map[string]string{"X-FacePal-App-Attestation": "stub.sbka.device1"}}, 403, "OPERATION_NOT_ALLOWED"},
		{"reconciliation file with a bank token", call{"payment-v1", "POST", "/v1/reconciliation-files", h.bearer(map[string]any{"azp": "sbka-connector"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"reconciliation part with a bank token", call{"payment-v1", "PUT", "/v1/reconciliation-files/rcf_01JF8Q2K9D4X7M5N3P2R6S8T0A/parts/1", h.bearer(map[string]any{"azp": "sbka-connector"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"reconciliation completion from a phone", call{"payment-v1", "POST", "/v1/reconciliation-files/rcf_01JF8Q2K9D4X7M5N3P2R6S8T0A/completion", map[string]string{"X-FacePal-App-Attestation": "stub.sbka.device1"}}, 403, "OPERATION_NOT_ALLOWED"},
		{"merchant on the bank API", call{"payment-v1", "GET", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", h.bearer(map[string]any{"azp": "mer.sbka.mer_001"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"merchant on the dashboard API", call{"gateway-v1", "GET", "/v1/payments?status=SENT", h.bearer(map[string]any{"azp": "mer.sbka.mer_001"})}, 403, "OPERATION_NOT_ALLOWED"},
		{"dashboard on the merchant API", call{"merchant-v1", "POST", "/v1/payment-requests", h.bearer(nil)}, 403, "OPERATION_NOT_ALLOWED"},
		{"merchant of an unknown bank", call{"merchant-v1", "POST", "/v1/payment-requests", h.bearer(map[string]any{"azp": "mer.nobank.mer_001"})}, 403, "CLIENT_UNKNOWN"},
		{"malformed merchant client", call{"merchant-v1", "POST", "/v1/payment-requests", h.bearer(map[string]any{"azp": "mer.sbka.mer/001"})}, 403, "CLIENT_UNKNOWN"},
		{"merchant of a suspended bank", call{"merchant-v1", "POST", "/v1/payment-requests", h.bearer(map[string]any{"azp": "mer.sbkx.mer_009"})}, 403, "TENANT_SUSPENDED"},
		{"dashboard API over mTLS", call{"gateway-v1", "GET", "/v1/payments", map[string]string{"X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, 403, "OPERATION_NOT_ALLOWED"},
		{"phone creating a request", call{"payment-v1", "POST", "/v1/payment-requests", map[string]string{"X-FacePal-App-Attestation": "stub.sbka.device1"}}, 403, "OPERATION_NOT_ALLOWED"},
		{"phone with a bad attestation", call{"payment-v1", "GET", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A", map[string]string{"X-FacePal-App-Attestation": "forged"}}, 401, "ATTESTATION_INVALID"},
		{"write without idempotency key", call{"payment-v1", "POST", "/v1/payment-requests", map[string]string{"Authorization": "Bearer " + h.token(map[string]any{"azp": "sbka-connector"}), "Idempotency-Key": ""}}, 400, "IDEMPOTENCY_KEY_REQUIRED"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			rec := h.do(c.call)
			if rec.Code != c.status || problemCode(t, rec) != c.code {
				t.Fatalf("want %d %s, got %d %s", c.status, c.code, rec.Code, rec.Body.String())
			}
			if rec.Header().Get("Content-Type") != "application/problem+json" {
				t.Fatalf("refusal is not a problem document")
			}
		})
	}
	if n := len(h.seen["cell-01"]) + len(h.seen["cell-02"]); n != 0 {
		t.Fatalf("%d refused calls reached a cell", n)
	}
}

func TestUnauthenticatedCallsAskForABearerToken(t *testing.T) {
	h := newHarness(t)
	rec := h.do(call{"gateway-v1", "GET", "/v1/payments", nil})
	if !strings.HasPrefix(rec.Header().Get("WWW-Authenticate"), "Bearer") {
		t.Fatalf("WWW-Authenticate = %q", rec.Header().Get("WWW-Authenticate"))
	}
}

func TestEachTenantLandsInItsCell(t *testing.T) {
	h := newHarness(t)
	cases := []struct {
		name    string
		c       call
		cell    string
		tenant  string
		caller  string
		opID    string
		subject string
	}{
		{"FacePal's pilot reports for bank A (ADR-0087)", call{"gateway-v1", "GET", "/v1/reports/RP-01?from=2026-12-01&to=2026-12-01", h.bearer(map[string]any{"azp": "sbka-pilot-reports"})}, "cell-01", "sbka", "oauth", "getReportData", "sbka-pilot-reports"},
		{"dashboard of bank A", call{"gateway-v1", "GET", "/v1/payments?status=SENT", h.bearer(nil)}, "cell-01", "sbka", "oauth", "searchPayments", "sbka-dashboard"},
		{"dashboard of bank C", call{"gateway-v1", "GET", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", h.bearer(map[string]any{"azp": "sbkc-dashboard"})}, "cell-02", "sbkc", "oauth", "", "sbkc-dashboard"},
		{"bank connector over mTLS", call{"payment-v1", "POST", "/v1/payment-requests", map[string]string{"X-Forwarded-Client-Cert": `By=spiffe://x;Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "cell-01", "sbka", "mtls", "createPaymentRequest", "CN=connector.sbka.sandbox.facepal.test"},
		{"connector reports a bank result", call{"payment-v1", "POST", "/v1/bank-results", map[string]string{"Idempotency-Key": "res-1", "X-Forwarded-Client-Cert": `By=spiffe://x;Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "cell-01", "sbka", "mtls", "submitBankResult", "CN=connector.sbka.sandbox.facepal.test"},
		{"connector announces a reconciliation file", call{"payment-v1", "POST", "/v1/reconciliation-files", map[string]string{"Idempotency-Key": "rcf-1", "X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "cell-01", "sbka", "mtls", "createReconciliationFile", "CN=connector.sbka.sandbox.facepal.test"},
		{"connector sends a part", call{"payment-v1", "PUT", "/v1/reconciliation-files/rcf_01JF8Q2K9D4X7M5N3P2R6S8T0A/parts/3", map[string]string{"Idempotency-Key": "rcp-1", "X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "cell-01", "sbka", "mtls", "uploadReconciliationFilePart", "CN=connector.sbka.sandbox.facepal.test"},
		{"connector completes the file", call{"payment-v1", "POST", "/v1/reconciliation-files/rcf_01JF8Q2K9D4X7M5N3P2R6S8T0A/completion", map[string]string{"Idempotency-Key": "rcc-1", "X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "cell-01", "sbka", "mtls", "completeReconciliationFile", "CN=connector.sbka.sandbox.facepal.test"},
		{"merchant server", call{"merchant-v1", "POST", "/v1/payment-requests", h.bearer(map[string]any{"azp": "mer.sbka.mer_001"})}, "cell-01", "sbka", "merchant", "merchantCreatePaymentRequest", "mer.sbka.mer_001"},
		{"merchant of bank C", call{"merchant-v1", "GET", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A/result", h.bearer(map[string]any{"azp": "mer.sbkc.mer_004"})}, "cell-02", "sbkc", "merchant", "", "mer.sbkc.mer_004"},
		{"phone reads a request", call{"payment-v1", "GET", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A", map[string]string{"X-FacePal-App-Attestation": "stub.sbkc.device7"}}, "cell-02", "sbkc", "phone", "getPaymentRequest", "device7"},
		{"phone approves", call{"payment-v1", "POST", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A/approval", map[string]string{"X-FacePal-App-Attestation": "stub.sbka.device1"}}, "cell-01", "sbka", "phone", "submitApproval", "device1"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			h.now = h.now.Add(5 * time.Second) // refill sbka's small test bucket between cases
			before := len(h.seen[c.cell])
			c.c.headers["X-FacePal-Tenant"] = "sbkx" // a spoofed header must be replaced
			rec := h.do(c.c)
			if rec.Code != 200 {
				t.Fatalf("status %d: %s", rec.Code, rec.Body.String())
			}
			if len(h.seen[c.cell]) != before+1 {
				t.Fatalf("did not reach %s", c.cell)
			}
			got := h.seen[c.cell][before]
			if got.Header.Get("X-FacePal-Tenant") != c.tenant || got.Header.Get("X-FacePal-Cell") != c.cell ||
				got.Header.Get("X-FacePal-Caller") != c.caller || got.Header.Get("X-FacePal-Client") != c.subject {
				t.Fatalf("identity headers %v", got.Header)
			}
			if c.opID != "" && got.Header.Get("X-FacePal-Operation") != c.opID {
				t.Fatalf("operation %q", got.Header.Get("X-FacePal-Operation"))
			}
			for _, hdr := range []string{"Authorization", "X-Forwarded-Client-Cert", "X-FacePal-App-Attestation"} {
				if got.Header.Get(hdr) != "" {
					t.Fatalf("%s leaked into the cell", hdr)
				}
			}
			if got.Header.Get("traceparent") == "" {
				t.Fatal("no traceparent")
			}
		})
	}
}

func TestPublicKeysNeedNoCredentials(t *testing.T) {
	h := newHarness(t)
	if rec := h.do(call{"payment-v1", "GET", "/.well-known/jwks.json", nil}); rec.Code != 200 {
		t.Fatalf("status %d", rec.Code)
	}
	// The app reads its bank's signed settings before it has enrolled anything.
	if rec := h.do(call{"payment-v1", "GET", "/v1/sdk-settings/sbka", nil}); rec.Code != 200 {
		t.Fatalf("settings: status %d", rec.Code)
	}
}

func TestAPhoneSignsInWithItsDeviceKey(t *testing.T) {
	dev := newTestDevice(t)
	var h *harness
	h = newHarness(t, func(c *Config) {
		c.Attestation = &DeviceProof{
			Directory: mapDirectory{dev.kid: {DeviceID: "dev_7", TenantID: "sbkc", Status: "ACTIVE", Public: &dev.key.PublicKey}},
			Now:       func() time.Time { return h.now },
		}
	})
	path := "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A"
	rec := h.do(call{"payment-v1", "GET", path, map[string]string{"X-FacePal-App-Attestation": dev.standard(t, "sbkc", "GET", path, h.now)}})
	if rec.Code != 200 {
		t.Fatalf("status %d: %s", rec.Code, rec.Body.String())
	}
	got := h.seen["cell-02"][len(h.seen["cell-02"])-1]
	if got.Header.Get("X-FacePal-Caller") != "phone" || got.Header.Get("X-FacePal-Tenant") != "sbkc" || got.Header.Get("X-FacePal-Client") != "dev_7" {
		t.Fatalf("identity headers %v", got.Header)
	}
	// A proof made for reading cannot approve.
	rec = h.do(call{"payment-v1", "POST", path + "/approval", map[string]string{"X-FacePal-App-Attestation": dev.standard(t, "sbkc", "GET", path, h.now)}})
	if rec.Code != 401 || problemCode(t, rec) != "ATTESTATION_INVALID" {
		t.Fatalf("status %d %s", rec.Code, rec.Body.String())
	}
}

func TestRateLimitPerTenant(t *testing.T) {
	h := newHarness(t)
	a := h.bearer(nil)                                     // sbka: burst 3, 1 per second
	c := h.bearer(map[string]any{"azp": "sbkc-dashboard"}) // sbkc: burst 100
	for i := 0; i < 3; i++ {
		if rec := h.do(call{"gateway-v1", "GET", "/v1/payments", a}); rec.Code != 200 {
			t.Fatalf("call %d: %d", i, rec.Code)
		}
	}
	rec := h.do(call{"gateway-v1", "GET", "/v1/payments", a})
	if rec.Code != 429 || problemCode(t, rec) != "RATE_LIMITED" {
		t.Fatalf("want 429, got %d %s", rec.Code, rec.Body.String())
	}
	if ra, err := strconv.Atoi(rec.Header().Get("Retry-After")); err != nil || ra < 1 {
		t.Fatalf("Retry-After = %q", rec.Header().Get("Retry-After"))
	}
	if rec := h.do(call{"gateway-v1", "GET", "/v1/payments", c}); rec.Code != 200 {
		t.Fatalf("another tenant was limited: %d", rec.Code)
	}
	h.now = h.now.Add(1100 * time.Millisecond) // one token refilled
	if rec := h.do(call{"gateway-v1", "GET", "/v1/payments", h.bearer(nil)}); rec.Code != 200 {
		t.Fatalf("not refilled: %d", rec.Code)
	}
}

func TestProductionAttestationRefusesEverythingUntilStageP(t *testing.T) {
	h := newHarness(t, func(c *Config) { c.Attestation = RefuseAttestation{} })
	rec := h.do(call{"payment-v1", "GET", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A", map[string]string{"X-FacePal-App-Attestation": "stub.sbka.device1"}})
	if rec.Code != 401 || problemCode(t, rec) != "ATTESTATION_INVALID" {
		t.Fatalf("got %d %s", rec.Code, rec.Body.String())
	}
}

func TestACellThatIsDownGives502(t *testing.T) {
	h := newHarness(t, func(c *Config) { c.Cells["cell-02"], _ = url.Parse("http://127.0.0.1:1") })
	rec := h.do(call{"gateway-v1", "GET", "/v1/payments", h.bearer(map[string]any{"azp": "sbkc-dashboard"})})
	if rec.Code != 502 || problemCode(t, rec) != "CELL_UNAVAILABLE" {
		t.Fatalf("got %d %s", rec.Code, rec.Body.String())
	}
}

func TestEveryContractOperationIsRouted(t *testing.T) {
	specs, err := LoadSpecs("../../contracts/openapi")
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]int{"payment-v1": 18, "merchant-v1": 5, "gateway-v1": 62} // settings history and connection test, ADR-0077
	for api, n := range want {
		if got := len(specs[api].Ops); got != n {
			t.Fatalf("%s: %d operations, want %d", api, got, n)
		}
		for _, op := range specs[api].Ops {
			path := op.Template
			for _, p := range []string{"{requestId}", "{paymentId}", "{refundId}", "{deviceId}", "{fpid}", "{cardRef}", "{id}", "{tenantId}", "{report_id}"} {
				path = strings.ReplaceAll(path, p, "x1")
			}
			path = regexpParam.ReplaceAllString(path, "x1")
			if got, _ := specs[api].Match(op.Method, path); got == nil || got.ID != op.ID {
				t.Fatalf("%s %s %s does not match itself", api, op.Method, path)
			}
		}
	}
}

func TestATenantFileCannotClaimAMerchantClient(t *testing.T) {
	cells := map[string]*url.URL{"cell-01": {Scheme: "http", Host: "cell-01.test"}}
	ts := []tenants.Tenant{{ID: "sbka", Cell: "cell-01", Clients: tenants.Clients{OAuthClientIDs: []string{"mer.sbkb.mer_001"}}}}
	if _, err := NewRouter(Config{Tenants: ts, Cells: cells}); err == nil {
		t.Fatal("a bank listed another bank's merchant client")
	}
}
