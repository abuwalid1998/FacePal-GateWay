package main

import (
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"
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
