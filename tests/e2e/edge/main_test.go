package main

import (
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

// The stand-in's cell side only joins bytes: the services' workload TLS passes through it
// untouched (ADR-0052), and it answers nothing itself.
func TestTheCellSideTunnelsToTheNamedServiceOnly(t *testing.T) {
	svc := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "engine "+r.URL.Path)
	}))
	defer svc.Close()
	u, _ := url.Parse(svc.URL)
	cell := httptest.NewServer(cellSide(map[string]*url.URL{"transaction-engine": u}, slog.New(slog.NewTextHandler(io.Discard, nil))))
	defer cell.Close()
	proxy, _ := url.Parse(cell.URL)

	for _, host := range []string{"transaction-engine:8080", "transaction-engine.cell-01:8080"} {
		tr := svc.Client().Transport.(*http.Transport).Clone()
		tr.Proxy = http.ProxyURL(proxy)
		tr.TLSClientConfig.ServerName = "example.com" // httptest's certificate; the tunnel never sees it
		c := &http.Client{Transport: tr, Timeout: 5 * time.Second}
		resp, err := c.Get("https://" + host + "/internal/v1/payments")
		if err != nil {
			t.Fatalf("%s: %v", host, err)
		}
		b, _ := io.ReadAll(resp.Body)
		_ = resp.Body.Close()
		if string(b) != "engine /internal/v1/payments" {
			t.Errorf("%s: %q", host, b)
		}
	}
	for _, tc := range []struct {
		method, target string
		want           int
	}{
		{http.MethodGet, cell.URL + "/internal/v1/payments", http.StatusMethodNotAllowed},
		{http.MethodConnect, "trust-engine:8080", http.StatusBadGateway},
	} {
		req, _ := http.NewRequest(tc.method, cell.URL, nil)
		if tc.method == http.MethodConnect {
			req.Host = tc.target
		} else {
			req.URL, _ = url.Parse(tc.target)
		}
		resp, err := http.DefaultTransport.RoundTrip(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != tc.want {
			t.Errorf("%s %s: %d, want %d", tc.method, tc.target, resp.StatusCode, tc.want)
		}
	}
}

// W4-15 (ADR-0053): like Envoy in a cluster, the front reaches the router over mutual TLS with
// the edge's Envoy SVID and accepts only the router's; without an SVID it stays plain HTTP.
func TestTheFrontReachesTheRouterAsTheEdgesEnvoy(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	for name, id := range map[string]string{"envoy": "spiffe://facepal.local/ns/edge/sa/envoy",
		"cell-router": "spiffe://facepal.local/ns/edge/sa/cell-router", "imposter": "spiffe://facepal.local/ns/edge/sa/imposter"} {
		s, err := ca.Issue(id)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.MkdirAll(filepath.Join(dir, name), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := ca.Write(filepath.Join(dir, name), s); err != nil {
			t.Fatal(err)
		}
	}
	serve := func(svid string) string {
		w, err := workload.New(filepath.Join(dir, svid), nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		// Not httptest's StartTLS: it would serve its own certificate instead of the SVID.
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		srv := &http.Server{Handler: http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
			id, _ := workload.IDOf(r.TLS.PeerCertificates[0])
			_, _ = io.WriteString(rw, id.String())
		}), TLSConfig: w.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
		go func() { _ = srv.ServeTLS(ln, "", "") }()
		t.Cleanup(func() { _ = srv.Close() })
		return "https://" + ln.Addr().String()
	}
	tr, err := routerTransport(filepath.Join(dir, "envoy"), "spiffe://facepal.local/ns/edge/sa/cell-router")
	if err != nil {
		t.Fatal(err)
	}
	c := &http.Client{Transport: tr, Timeout: 5 * time.Second}
	resp, err := c.Get(serve("cell-router") + "/v1/payment-requests")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if string(b) != "spiffe://facepal.local/ns/edge/sa/envoy" {
		t.Errorf("the router saw %q", b)
	}
	if _, err := c.Get(serve("imposter") + "/v1/payment-requests"); err == nil {
		t.Error("the front accepted a server that is not the router")
	}
	if plain, err := routerTransport("", ""); err != nil || plain == nil {
		t.Errorf("without an SVID: %v", err)
	}
	if _, err := routerTransport(filepath.Join(dir, "envoy"), "not-an-id"); err == nil {
		t.Error("a bad ROUTER_ID was accepted")
	}
}
