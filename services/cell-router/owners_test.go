package main

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"sync"
	"testing"
)

func TestEveryContractOperationHasAnOwner(t *testing.T) {
	specs, err := LoadSpecs("../../contracts/openapi")
	if err != nil {
		t.Fatal(err)
	}
	owners, err := LoadOwners("owners.yaml", specs)
	if err != nil {
		t.Fatal(err)
	}
	if got := owners.Service("payment-v1", "submitApproval"); got != "payment-request" {
		t.Fatalf("submitApproval owned by %q", got)
	}
	for _, op := range []string{"searchPayments", "resendMerchantWebhook"} {
		if got := owners.Service("gateway-v1", op); got != "gateway-api" {
			t.Fatalf("%s owned by %q: dashboard actions must pass the actor check", op, got)
		}
	}
	if got := owners.Service("gateway-v1", "streamEvents"); got != "notifications" {
		t.Fatalf("streamEvents owned by %q", got)
	}
}

func TestOwnersRefusesAMissingOwnerOrABadName(t *testing.T) {
	specs, _ := LoadSpecs("../../contracts/openapi")
	dir := t.TempDir()
	write := func(body string) string {
		p := dir + "/owners.yaml"
		if err := writeFile(p, body); err != nil {
			t.Fatal(err)
		}
		return p
	}
	if _, err := LoadOwners(write("payment-v1:\n  submitApproval: payment-request\n"), specs); err == nil {
		t.Fatal("operations without an owner were accepted")
	}
	if _, err := LoadOwners(write("payment-v1:\n  \"*\": \"Payment Request!\"\n"), specs); err == nil {
		t.Fatal("a bad service name was accepted")
	}
	if _, err := LoadOwners(write("payment-v1:\n  \"*\": payment-request\n  submitAproval: payment-request\n"), specs); err == nil {
		t.Fatal("an operation the contract does not have was accepted")
	}
}

// With SERVICE_HOST, each operation goes to its own service in the tenant's cell.
func TestRequestsGoToTheOwningServiceInTheTenantsCell(t *testing.T) {
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(r.Header.Get("X-FacePal-Operation")))
	}))
	defer backend.Close()
	var mu sync.Mutex
	var dialled []string
	transport := &http.Transport{DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
		mu.Lock()
		dialled = append(dialled, addr)
		mu.Unlock()
		return (&net.Dialer{}).DialContext(ctx, network, backend.Listener.Addr().String())
	}}
	specs, _ := LoadSpecs("../../contracts/openapi")
	owners, err := LoadOwners("owners.yaml", specs)
	if err != nil {
		t.Fatal(err)
	}
	h := newHarness(t, func(c *Config) {
		c.ServiceHost = "{service}.{cell}.svc.test:8080"
		c.Owners = owners
		c.Transport = transport
	})
	cases := []struct {
		c    call
		want string
	}{
		{call{"payment-v1", "POST", "/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A/approval", map[string]string{"X-FacePal-App-Attestation": "stub.sbkc.device7"}}, "payment-request.cell-02.svc.test:8080"},
		{call{"payment-v1", "GET", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", h.bearer(map[string]any{"azp": "sbka-connector"})}, "transaction-engine.cell-01.svc.test:8080"},
		{call{"payment-v1", "POST", "/v1/devices/dev_01JF8Q2K9D4X7M5N3P2R6S8T0A/revocations", map[string]string{"X-Forwarded-Client-Cert": `Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`}}, "fpid-vault.cell-01.svc.test:8080"},
	}
	for _, tc := range cases {
		mu.Lock()
		dialled = nil
		mu.Unlock()
		h.now = h.now.Add(5e9) // refill the rate limit
		rec := h.do(tc.c)
		if rec.Code != http.StatusOK {
			t.Fatalf("%s %s: %d %s", tc.c.method, tc.c.path, rec.Code, rec.Body.String())
		}
		mu.Lock()
		got := dialled
		mu.Unlock()
		if len(got) != 1 || got[0] != tc.want {
			t.Fatalf("%s %s went to %v, want %s", tc.c.method, tc.c.path, got, tc.want)
		}
	}
}

func writeFile(path, body string) error { return os.WriteFile(path, []byte(body), 0o600) }

func TestInternalContractsAreNeverRouted(t *testing.T) {
	specs, err := LoadSpecs("../../contracts/openapi")
	if err != nil {
		t.Fatal(err)
	}
	for _, internal := range []string{"risk-v1", "token-v1"} {
		if _, ok := specs[internal]; ok {
			t.Fatalf("%s is an in-cell API but the edge loaded it", internal)
		}
	}
	for _, public := range []string{"payment-v1", "merchant-v1", "gateway-v1"} {
		if _, ok := specs[public]; !ok {
			t.Fatalf("%s not loaded", public)
		}
	}
}
