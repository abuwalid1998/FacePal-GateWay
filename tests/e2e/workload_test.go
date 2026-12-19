//go:build e2e

package e2e

import (
	"crypto/tls"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

// The cell's services speak workload TLS (ADR-0052). The runner calls them as the test caller
// e2e-runner, which run.sh lists in WORKLOAD_TEST_CALLERS: it reaches the paths
// contracts/callers.yaml lists and no others, and checks each service's SPIFFE ID.
var stack = as("e2e-runner")

func as(name string) *http.Client {
	dir := os.Getenv("E2E_SVID")
	if dir != "" {
		dir = filepath.Join(dir, name)
	}
	tr, err := workloadtest.StackTransport(dir, os.Getenv("E2E_WORKLOAD_SERVERS"))
	if err != nil {
		panic(err)
	}
	return &http.Client{Transport: tr, Timeout: 30 * time.Second}
}

// localCell is merchant-api as the POS test terminal (a plain JVM program) reaches it without
// the edge: the runner forwards its calls over workload TLS, as the cell router would.
func localCell(t *testing.T) string {
	t.Helper()
	u, err := url.Parse(merchantAPIURL)
	if err != nil {
		t.Fatal(err)
	}
	p := httputil.NewSingleHostReverseProxy(u)
	p.Transport = stack.Transport
	srv := httptest.NewServer(p)
	t.Cleanup(srv.Close)
	return srv.URL
}

// cellServices are the services' https base URLs from E2E_WORKLOAD_SERVERS.
func cellServices(t *testing.T) []string {
	t.Helper()
	var out []string
	for _, pair := range strings.Split(os.Getenv("E2E_WORKLOAD_SERVERS"), ",") {
		if host, _, ok := strings.Cut(pair, "="); ok {
			out = append(out, "https://"+host)
		}
	}
	if len(out) == 0 {
		t.Skip("E2E_WORKLOAD_SERVERS is not set (tests/e2e/run.sh)")
	}
	return out
}

func problem(t *testing.T, c *http.Client, u string) (int, string, error) {
	t.Helper()
	resp, err := c.Get(u)
	if err != nil {
		return 0, "", err
	}
	defer func() { _ = resp.Body.Close() }()
	raw, _ := io.ReadAll(resp.Body)
	var p struct{ Code string }
	_ = json.Unmarshal(raw, &p)
	return resp.StatusCode, p.Code, nil
}

// W4-07: no service in the cell answers a caller without a workload SVID, over plain HTTP or
// over TLS without a client certificate.
func TestASVS9_2_2NoCellServiceAnswersWithoutAWorkloadSVID(t *testing.T) {
	//nolint:gosec // the probe must reach the handshake; it presents no certificate
	bare := &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}}
	plain := &http.Client{Timeout: 10 * time.Second}
	for _, base := range cellServices(t) {
		if status, _, err := problem(t, plain, "http"+strings.TrimPrefix(base, "https")+"/v1/w4-probe"); err == nil && status < 400 {
			t.Errorf("%s answered plain HTTP with %d", base, status)
		}
		if status, code, err := problem(t, bare, base+"/v1/w4-probe"); err == nil {
			t.Errorf("%s answered a TLS caller without a certificate: %d %s", base, status, code)
		}
	}
}

// W4-07: a workload of FacePal's own trust domain that contracts/callers.yaml does not name is
// refused everywhere, and the test runner reaches listed paths only.
func TestASVS1_2_2AnUnlistedCallerIsRefusedByEveryCellService(t *testing.T) {
	unlisted := as("unlisted")
	for _, base := range cellServices(t) {
		status, code, err := problem(t, unlisted, base+"/v1/w4-probe")
		if err != nil || status != http.StatusForbidden || code != "CALLER_NOT_ALLOWED" {
			t.Errorf("%s: an unlisted caller got %d %q %v, want 403 CALLER_NOT_ALLOWED", base, status, code, err)
		}
		status, code, err = problem(t, stack, base+"/internal/v1/w4-not-in-the-callers-file")
		if err != nil || status != http.StatusForbidden || code != "CALLER_NOT_ALLOWED" {
			t.Errorf("%s: the test runner on an unlisted path got %d %q %v, want 403 CALLER_NOT_ALLOWED", base, status, code, err)
		}
	}
}
