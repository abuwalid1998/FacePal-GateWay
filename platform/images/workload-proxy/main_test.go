package main

import (
	"crypto/tls"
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

const td = "spiffe://facepal.local"

func svids(t *testing.T, names map[string]string) string {
	t.Helper()
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	for name, id := range names {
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
	return dir
}

func load(t *testing.T, dir string) *workload.Workload {
	t.Helper()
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

// W4-16 (ADR-0054): the proxy gives a server FacePal cannot change (the risk model's KServe
// container, Feast) the same workload TLS as every service: mutual TLS with the pod's SVID, and
// only the callers contracts/callers.yaml names reach the server behind it, unchanged.
func TestASVS1_2_2TheProxyPassesOnlyTheNamedCallers(t *testing.T) {
	dir := svids(t, map[string]string{
		"model": td + "/ns/ml/sa/risk-model", "engine": td + "/ns/cell-01/sa/risk-engine",
		"payments": td + "/ns/cell-01/sa/payment-request",
	})
	reached := 0
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reached++
		_, _ = io.WriteString(w, r.Method+" "+r.URL.Path)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	model := load(t, filepath.Join(dir, "model"))
	srv := &http.Server{Handler: handler(model, u), TLSConfig: model.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	defer func() { _ = srv.Close() }()
	base := "https://" + ln.Addr().String()

	modelID, _ := workload.ParseID(td + "/ns/ml/sa/risk-model")
	as := func(name string) *http.Client {
		w := load(t, filepath.Join(dir, name))
		return &http.Client{Timeout: 2 * time.Second, Transport: w.TransportTo(func(*http.Request) (workload.ID, error) { return modelID, nil })}
	}
	call := func(c *http.Client, method, path string) (int, string) {
		req, _ := http.NewRequest(method, base+path, nil)
		resp, err := c.Do(req)
		if err != nil {
			return 0, err.Error()
		}
		defer func() { _ = resp.Body.Close() }()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, string(b)
	}
	if code, body := call(as("engine"), http.MethodPost, "/v2/models/facepal-risk/infer"); code != 200 || body != "POST /v2/models/facepal-risk/infer" || reached != 1 {
		t.Fatalf("the risk engine: %d %q, reached %d", code, body, reached)
	}
	if code, _ := call(as("engine"), http.MethodGet, "/v2/models/facepal-risk"); code != 200 || reached != 2 {
		t.Fatalf("the risk engine reading the metadata: %d, reached %d", code, reached)
	}
	if code, _ := call(as("payments"), http.MethodPost, "/v2/models/facepal-risk/infer"); code != http.StatusForbidden || reached != 2 {
		t.Fatalf("another cell service: %d, reached %d", code, reached)
	}
	if code, _ := call(as("engine"), http.MethodPost, "/v2/repository/models/facepal-risk/unload"); code != http.StatusForbidden || reached != 2 {
		t.Fatalf("the risk engine on the model repository API: %d, reached %d", code, reached)
	}
	//nolint:gosec // the probe must reach the handshake; it presents no certificate
	bare := &http.Client{Timeout: 2 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}}
	if code, _ := call(bare, http.MethodPost, "/v2/models/facepal-risk/infer"); code != 0 || reached != 2 {
		t.Fatalf("no client certificate: %d, reached %d", code, reached)
	}
}

// Kubelet probes the plain management port; ready means the server behind is ready.
func TestReadinessFollowsTheServerBehind(t *testing.T) {
	ready := false
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v2/health/ready" || !ready {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	m := httptest.NewServer(management(u, "/v2/health/ready"))
	defer m.Close()
	get := func(path string) int {
		resp, err := http.Get(m.URL + path)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	if get("/healthz") != 200 || get("/readyz") != http.StatusServiceUnavailable {
		t.Fatal("ready before the server behind")
	}
	ready = true
	if get("/readyz") != 200 {
		t.Fatal("not ready once the server behind is")
	}
}

// The proxy exists to add workload TLS: without an SVID it does not start.
func TestTheProxyNeedsAnSVID(t *testing.T) {
	env := map[string]string{"UPSTREAM_URL": "http://127.0.0.1:8080"}
	if err := run(func(k string) string { return env[k] }); err == nil {
		t.Fatal("started without WORKLOAD_TLS_DIR")
	}
}

// The servers behind the proxy speak GET and POST; anything else stops at the proxy, and the
// server's own Server header (its version) does not leave the pod (ASVS 14.5.1, 14.3.3).
func TestASVS14_5_1TheProxyPassesOnlyGetAndPostAndHidesTheServer(t *testing.T) {
	dir := svids(t, map[string]string{"model": td + "/ns/ml/sa/risk-model", "engine": td + "/ns/cell-01/sa/risk-engine"})
	reached := 0
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		reached++
		w.Header().Set("Server", "facepal-risk-model Python/3.13.1")
		w.WriteHeader(http.StatusOK)
	}))
	defer upstream.Close()
	u, _ := url.Parse(upstream.URL)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	model := load(t, filepath.Join(dir, "model"))
	srv := &http.Server{Handler: handler(model, u), TLSConfig: model.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	defer func() { _ = srv.Close() }()
	modelID, _ := workload.ParseID(td + "/ns/ml/sa/risk-model")
	engine := load(t, filepath.Join(dir, "engine"))
	c := &http.Client{Timeout: 2 * time.Second, Transport: engine.TransportTo(func(*http.Request) (workload.ID, error) { return modelID, nil })}
	for _, m := range []string{http.MethodDelete, http.MethodPut, "TRACE", "PROPFIND"} {
		req, _ := http.NewRequest(m, "https://"+ln.Addr().String()+"/v2/models/facepal-risk/infer", nil)
		resp, err := c.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusMethodNotAllowed || reached != 0 {
			t.Fatalf("%s: %d, reached %d", m, resp.StatusCode, reached)
		}
	}
	resp, err := c.Get("https://" + ln.Addr().String() + "/v2/models/facepal-risk")
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK || reached != 1 || resp.Header.Get("Server") != "" {
		t.Fatalf("GET: %d, reached %d, Server %q", resp.StatusCode, reached, resp.Header.Get("Server"))
	}
}
