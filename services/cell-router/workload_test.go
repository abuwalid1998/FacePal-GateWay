package main

import (
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

func svid(t *testing.T, ca *workloadtest.CA, id string) *workload.Workload {
	t.Helper()
	dir := t.TempDir()
	s, err := ca.Issue(id)
	if err != nil {
		t.Fatal(err)
	}
	if err := ca.Write(dir, s); err != nil {
		t.Fatal(err)
	}
	callers, err := workload.LoadCallers()
	if err != nil {
		t.Fatal(err)
	}
	w, err := workload.New(dir, callers, nil)
	if err != nil {
		t.Fatal(err)
	}
	w.Log = slog.New(slog.NewTextHandler(io.Discard, nil))
	return w
}

// ADR-0052: the router presents its SVID to the owning service and accepts only that service
// in the tenant's cell. Here cell-01's gateway-api also stands at cell-02's address.
func TestASVS1_9_2TheRouterReachesOnlyTheOwnerInTheTenantsCell(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	gw := svid(t, ca, "spiffe://facepal.local/ns/cell-01/sa/gateway-api")
	reached := 0
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: gw.Authorize(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		reached++
		w.WriteHeader(http.StatusOK)
	})), TLSConfig: gw.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	t.Cleanup(func() { _ = srv.Close() })
	u, _ := url.Parse("https://" + ln.Addr().String())

	router := svid(t, ca, "spiffe://facepal.local/ns/edge/sa/cell-router")
	h := newHarness(t, func(c *Config) {
		c.Cells = map[string]*url.URL{"cell-01": u, "cell-02": u}
		owners, err := LoadOwners("owners.yaml", c.Specs)
		if err != nil {
			t.Fatal(err)
		}
		c.Owners = owners
		c.Workload = router
	})
	if rec := h.do(call{"gateway-v1", "GET", "/v1/payments?status=SENT", h.bearer(nil)}); rec.Code != 200 || reached != 1 {
		t.Fatalf("bank A's dashboard: %d, reached %d", rec.Code, reached)
	}
	rec := h.do(call{"gateway-v1", "GET", "/v1/payments/pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", h.bearer(map[string]any{"azp": "sbkc-dashboard"})})
	if rec.Code != http.StatusBadGateway || reached != 1 {
		t.Fatalf("bank C's dashboard at cell-01's gateway: %d, reached %d", rec.Code, reached)
	}
}

func TestWorkloadTLSNeedsTheOwnersFile(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	router := svid(t, ca, "spiffe://facepal.local/ns/edge/sa/cell-router")
	if _, err := NewRouter(Config{Workload: router}); err == nil {
		t.Fatal("a router with workload TLS and no owners was built")
	}
}

// The device key lookup goes to the FPID vault of the tenant's cell, and only to it.
func TestASVS1_9_2TheDeviceLookupReachesOnlyTheVaultOfTheTenantsCell(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	vault := svid(t, ca, "spiffe://facepal.local/ns/cell-01/sa/fpid-vault")
	reached := 0
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: vault.Authorize(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		reached++
		w.WriteHeader(http.StatusNotFound)
	})), TLSConfig: vault.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	t.Cleanup(func() { _ = srv.Close() })
	u, _ := url.Parse("https://" + ln.Addr().String())

	router := svid(t, ca, "spiffe://facepal.local/ns/edge/sa/cell-router")
	cellOf := map[string]string{"sbka": "cell-01", "sbkc": "cell-02"}
	d := &HTTPDeviceDirectory{
		Base:   func(string) (*url.URL, bool) { return u, true },
		Client: &http.Client{Transport: router.ContextTransport(), Timeout: 2 * time.Second},
		Server: func(tenant string) (workload.ID, error) { return router.IDIn("fpid-vault", cellOf[tenant]) },
		TTL:    time.Second, Now: time.Now,
	}
	if _, err := d.Lookup(t.Context(), "sbka", "k1"); err != ErrDeviceUnknown || reached != 1 {
		t.Fatalf("bank A's vault: %v, reached %d", err, reached)
	}
	if _, err := d.Lookup(t.Context(), "sbkc", "k1"); err == nil || err == ErrDeviceUnknown || reached != 1 {
		t.Fatalf("bank C's lookup at cell-01's vault: %v, reached %d", err, reached)
	}
}
