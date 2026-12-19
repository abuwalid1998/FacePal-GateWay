package main

import (
	"crypto/tls"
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

// W4-15 (ADR-0053): the router serves mutual TLS and answers only the edge's Envoy. Another
// workload of the edge, which could otherwise forge the X-Forwarded-Client-Cert that the router
// trusts from Envoy, is refused before routing, and so is a caller without a certificate.
func TestASVS1_2_2TheRouterAnswersOnlyTheEdgesEnvoy(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	router := svid(t, ca, "spiffe://facepal.local/ns/edge/sa/cell-router")
	routed := 0
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := apiServer(ln.Addr().String(), http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		routed++
		w.WriteHeader(http.StatusNoContent)
	}), router)
	srv.ErrorLog = log.New(io.Discard, "", 0)
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	t.Cleanup(func() { _ = srv.Close() })
	base := "https://" + ln.Addr().String()
	routerID, _ := workload.ParseID("spiffe://facepal.local/ns/edge/sa/cell-router")
	as := func(id string) *http.Client {
		w := svid(t, ca, id)
		return &http.Client{Timeout: 2 * time.Second, Transport: w.TransportTo(func(*http.Request) (workload.ID, error) { return routerID, nil })}
	}
	get := func(c *http.Client, path string) int {
		req, _ := http.NewRequest(http.MethodGet, base+path, nil)
		req.Header.Set("X-Forwarded-Client-Cert", `Hash=00;Subject="CN=sbka-connector"`)
		resp, err := c.Do(req)
		if err != nil {
			return 0
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	if got := get(as("spiffe://facepal.local/ns/edge/sa/envoy"), "/v1/payment-requests/pr_1"); got != http.StatusNoContent || routed != 1 {
		t.Fatalf("Envoy: %d, routed %d", got, routed)
	}
	if got := get(as("spiffe://facepal.local/ns/edge/sa/intruder"), "/v1/payment-requests/pr_1"); got != http.StatusForbidden || routed != 1 {
		t.Fatalf("another edge workload with a forged client certificate header: %d, routed %d", got, routed)
	}
	if got := get(as("spiffe://facepal.local/ns/cell-01/sa/gateway-api"), "/v1/payments"); got != http.StatusForbidden || routed != 1 {
		t.Fatalf("a cell service: %d, routed %d", got, routed)
	}
	//nolint:gosec // the probe must reach the handshake; it presents no certificate
	bare := &http.Client{Timeout: 2 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}}
	if got := get(bare, "/v1/payment-requests/pr_1"); got != 0 || routed != 1 {
		t.Fatalf("a caller without a certificate: %d, routed %d", got, routed)
	}
}

// Without WORKLOAD_TLS_DIR (local runs without SVIDs) the router serves plain HTTP as before.
func TestTheRouterServesPlainHTTPWithoutWorkloadTLS(t *testing.T) {
	srv := apiServer(":0", http.NotFoundHandler(), nil)
	if srv.TLSConfig != nil {
		t.Fatal("TLS configured without an SVID")
	}
}
