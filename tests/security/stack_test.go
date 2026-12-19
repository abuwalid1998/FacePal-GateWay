//go:build security

// Package security checks the running local stack from outside for the ASVS 4.0.3 requirements
// a probe can prove (stage W, W.4, ADR-0051): what an error shows, which methods answer, what the
// headers give away, what a huge body does, which management endpoints exist, CORS, and the
// connector's TLS. tests/security/run.sh starts the stack and runs it; each test names the ASVS
// requirement it proves, and docs/security/asvs.yaml points back here.
package security

import (
	"bufio"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

// service is one production service of the local stack: STACK_SERVICES holds
// name|main URL|management URL|a POST path, separated by semicolons.
type service struct{ name, main, mgmt, post string }

func services(t *testing.T) []service {
	t.Helper()
	raw := os.Getenv("STACK_SERVICES")
	if raw == "" {
		t.Fatal("STACK_SERVICES is not set: run tests/security/run.sh")
	}
	var out []service
	for _, s := range strings.Split(raw, ";") {
		f := strings.Split(s, "|")
		if len(f) != 4 {
			t.Fatalf("STACK_SERVICES entry %q", s)
		}
		out = append(out, service{f[0], f[1], f[2], f[3]})
	}
	return out
}

// client calls the services as the test caller e2e-runner: the cell's services speak workload
// TLS (ADR-0052) and answer it on the paths contracts/callers.yaml lists; other paths get 403.
var client = func() *http.Client {
	dir := os.Getenv("STACK_SVID")
	if dir != "" {
		dir = filepath.Join(dir, "e2e-runner")
	}
	tr, err := workloadtest.StackTransport(dir, os.Getenv("STACK_WORKLOAD_SERVERS"))
	if err != nil {
		panic(err)
	}
	return &http.Client{Timeout: 10 * time.Second, Transport: tr}
}()

// dial opens a raw connection to u's host: TLS with the runner's SVID for an https service.
func dial(u *url.URL) (net.Conn, error) {
	if u.Scheme != "https" {
		return net.DialTimeout("tcp", u.Host, 5*time.Second)
	}
	dir := filepath.Join(os.Getenv("STACK_SVID"), "e2e-runner")
	cert, err := tls.LoadX509KeyPair(filepath.Join(dir, "svid.pem"), filepath.Join(dir, "svid_key.pem"))
	if err != nil {
		return nil, err
	}
	//nolint:gosec // a probe of the body limit; the client above checks the servers' IDs
	cfg := &tls.Config{Certificates: []tls.Certificate{cert}, InsecureSkipVerify: true, MinVersion: tls.VersionTLS13}
	return tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, "tcp", u.Host, cfg)
}

func do(t *testing.T, method, u string, body io.Reader, header map[string]string) (*http.Response, string) {
	t.Helper()
	req, err := http.NewRequest(method, u, body)
	if err != nil {
		t.Fatal(err)
	}
	for k, v := range header {
		req.Header.Set(k, v)
	}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("%s %s: %v", method, u, err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<16))
	return resp, string(b)
}

// internals are what an error must never show: stack frames, class and package names, framework
// pages.
var internals = regexp.MustCompile(`(?i)exception|\bat (java|org|example|kotlin|jdk)\.|goroutine \d|\.kt:\d|\.go:\d|springframework|whitelabel|jakarta\.|com\.fasterxml|panic:`)

func write() map[string]string {
	return map[string]string{"Content-Type": "application/json", "Idempotency-Key": fmt.Sprintf("w4-%d", time.Now().UnixNano())}
}

// The probes an error must survive: a body that is not JSON, JSON of the wrong shape, an unknown
// path and a method the path does not take.
func errorProbes(s service) []struct{ method, url, body string } {
	return []struct{ method, url, body string }{
		{http.MethodPost, s.main + s.post, `{"amount": `},
		{http.MethodPost, s.main + s.post, `{"amount": {"value": [1, 2]}, "currency": 7}`},
		{http.MethodGet, s.main + "/w4-no-such-path/%c0%ae%c0%ae/etc/passwd", ""},
		{http.MethodDelete, s.main + s.post, ""},
	}
}

func TestASVS7_4_1ErrorsShowNoInternals(t *testing.T) {
	for _, s := range services(t) {
		for _, p := range errorProbes(s) {
			resp, body := do(t, p.method, p.url, strings.NewReader(p.body), write())
			if resp.StatusCode >= 500 {
				t.Errorf("%s: %s %s answered %d: a client mistake must be a 4xx", s.name, p.method, p.url, resp.StatusCode)
			}
			if m := internals.FindString(body); m != "" {
				t.Errorf("%s: %s %s shows %q in its error: %.200s", s.name, p.method, p.url, m, body)
			}
		}
	}
}

func TestASVS14_5_1TraceAndUnknownMethodsAreRefused(t *testing.T) {
	for _, s := range services(t) {
		for _, m := range []string{"TRACE", "TRACK", "PROPFIND"} {
			resp, body := do(t, m, s.main+s.post, nil, map[string]string{"X-W4-Echo": "w4-marker"})
			if resp.StatusCode < 400 {
				t.Errorf("%s: %s %s answered %d", s.name, m, s.post, resp.StatusCode)
			}
			if strings.Contains(body, "w4-marker") {
				t.Errorf("%s: %s echoes the request headers", s.name, m)
			}
		}
	}
}

var version = regexp.MustCompile(`\d+\.\d+`)

func TestASVS14_3_3HeadersGiveAwayNoVersions(t *testing.T) {
	for _, s := range services(t) {
		for _, u := range []string{s.main + s.post, s.main + "/w4-no-such-path", s.mgmt + "/actuator/health"} {
			resp, _ := do(t, http.MethodGet, u, nil, nil)
			for _, h := range []string{"Server", "X-Powered-By", "X-AspNet-Version", "X-Application-Context"} {
				if v := resp.Header.Get(h); v != "" && (h != "Server" || version.MatchString(v)) {
					t.Errorf("%s: %s carries %s: %s", s.name, u, h, v)
				}
			}
		}
	}
}

func TestASVS14_4_4EveryAnswerSaysNosniff(t *testing.T) {
	for _, s := range services(t) {
		for _, p := range errorProbes(s) {
			resp, body := do(t, p.method, p.url, strings.NewReader(p.body), write())
			if got := resp.Header.Get("X-Content-Type-Options"); got != "nosniff" {
				t.Errorf("%s: %s %s answers without X-Content-Type-Options: nosniff", s.name, p.method, p.url)
			}
			// V14.4.1: a body says what it is.
			if body != "" && resp.Header.Get("Content-Type") == "" {
				t.Errorf("%s: %s %s answers a body without Content-Type", s.name, p.method, p.url)
			}
		}
	}
}

// A body far over the limit is refused from its Content-Length, before it is read: the probe
// announces 64 MiB, sends 1 KiB and waits. A service that reads on until the body ends never
// answers.
func TestASVS12_1_1AHugeBodyIsRefusedBeforeItIsRead(t *testing.T) {
	for _, s := range services(t) {
		u, err := url.Parse(s.main + s.post)
		if err != nil {
			t.Fatal(err)
		}
		conn, err := dial(u)
		if err != nil {
			t.Fatalf("%s: %v", s.name, err)
		}
		fmt.Fprintf(conn, "POST %s HTTP/1.1\r\nHost: %s\r\nContent-Type: application/json\r\nIdempotency-Key: w4-%d\r\n"+
			"Content-Length: %d\r\n\r\n{\"padding\":\"%s", u.RequestURI(), u.Host, time.Now().UnixNano(), 64<<20, strings.Repeat("a", 1024))
		_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
		line, err := bufio.NewReader(conn).ReadString('\n')
		_ = conn.Close()
		if err != nil {
			t.Errorf("%s: no answer within 5 s to a 64 MiB body announced on %s (it waits to read it all)", s.name, s.post)
			continue
		}
		// Any prompt refusal will do: 413 from the limit, or an earlier 4xx (no route, no
		// credentials) that never reads the body either.
		if f := strings.Fields(line); len(f) < 2 || !strings.HasPrefix(f[1], "4") {
			t.Errorf("%s: a 64 MiB body on %s answered %q", s.name, s.post, strings.TrimSpace(line))
		}
	}
}

// Management endpoints give health, info and metrics only; nothing that shows configuration,
// memory, threads or lets a caller change log levels or stop the service.
func TestASVS14_3_2NoDebugOrManagementEndpointsBeyondHealthAndMetrics(t *testing.T) {
	risky := []string{"env", "heapdump", "threaddump", "loggers", "beans", "configprops", "mappings", "shutdown",
		"httpexchanges", "scheduledtasks", "caches", "conditions", "jolokia"}
	for _, s := range services(t) {
		for _, base := range []string{s.main, s.mgmt} {
			paths := []string{"/debug/pprof/", "/debug/vars"}
			for _, r := range risky {
				paths = append(paths, "/actuator/"+r)
			}
			for _, p := range paths {
				resp, _ := do(t, http.MethodGet, base+p, nil, nil)
				if resp.StatusCode < 300 {
					t.Errorf("%s: %s%s answered %d", s.name, base, p, resp.StatusCode)
				}
			}
		}
		if resp, _ := do(t, http.MethodGet, s.main+"/actuator/prometheus", nil, nil); resp.StatusCode < 300 {
			t.Errorf("%s: metrics are on the service port, not only the management port", s.name)
		}
	}
}

func TestASVS14_5_3CorsTrustsNoForeignOrigin(t *testing.T) {
	const evil = "https://w4-evil.example"
	for _, s := range services(t) {
		resp, _ := do(t, http.MethodOptions, s.main+s.post, nil, map[string]string{
			"Origin": evil, "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "content-type,idempotency-key"})
		get, _ := do(t, http.MethodGet, s.main+s.post, nil, map[string]string{"Origin": evil})
		for _, r := range []*http.Response{resp, get} {
			if a := r.Header.Get("Access-Control-Allow-Origin"); a == "*" || a == evil || a == "null" {
				t.Errorf("%s: %s %s allows origin %q", s.name, r.Request.Method, s.post, a)
			}
		}
	}
}

// The connector faces the bank's network: TLS 1.2 or newer, only AEAD suites with forward
// secrecy, and a client certificate from FacePal's CA.
func TestASVS9_1_2And9_1_3ConnectorTLSIsModernAndMutual(t *testing.T) {
	addr := os.Getenv("STACK_CONNECTOR_TLS")
	pki := os.Getenv("STACK_PKI")
	if addr == "" || pki == "" {
		t.Fatal("STACK_CONNECTOR_TLS and STACK_PKI are not set: run tests/security/run.sh")
	}
	cert, err := tls.LoadX509KeyPair(filepath.Join(pki, "engine.crt"), filepath.Join(pki, "engine.key"))
	if err != nil {
		t.Fatal(err)
	}
	caPEM, err := os.ReadFile(filepath.Join(pki, "ca.crt"))
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AppendCertsFromPEM(caPEM)
	host, _, _ := net.SplitHostPort(addr)
	dial := func(cfg *tls.Config) error {
		cfg.RootCAs, cfg.ServerName = roots, host
		c, err := tls.DialWithDialer(&net.Dialer{Timeout: 5 * time.Second}, "tcp", addr, cfg)
		if err != nil {
			return err
		}
		defer c.Close()
		// TLS 1.3 reports a refused client certificate on the first read.
		_ = c.SetDeadline(time.Now().Add(5 * time.Second))
		if _, err := fmt.Fprintf(c, "GET /healthz HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", host); err != nil {
			return err
		}
		_, err = bufio.NewReader(c).ReadString('\n')
		return err
	}
	certs := []tls.Certificate{cert}
	if err := dial(&tls.Config{Certificates: certs, MinVersion: tls.VersionTLS12}); err != nil {
		t.Fatalf("a client with FacePal's certificate cannot connect: %v", err)
	}
	if err := dial(&tls.Config{MinVersion: tls.VersionTLS12}); err == nil {
		t.Error("a client without a certificate is answered")
	}
	for _, v := range []uint16{tls.VersionTLS10, tls.VersionTLS11} {
		if err := dial(&tls.Config{Certificates: certs, MinVersion: v, MaxVersion: v}); err == nil { //nolint:gosec // probing that the server refuses it
			t.Errorf("%s is accepted", tls.VersionName(v))
		}
	}
	weak := []uint16{
		tls.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA, tls.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
		tls.TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA, tls.TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA,
		tls.TLS_RSA_WITH_AES_128_GCM_SHA256, tls.TLS_RSA_WITH_AES_128_CBC_SHA, tls.TLS_RSA_WITH_3DES_EDE_CBC_SHA,
	}
	for _, c := range weak {
		cfg := &tls.Config{Certificates: certs, MinVersion: tls.VersionTLS12, MaxVersion: tls.VersionTLS12, CipherSuites: []uint16{c}} //nolint:gosec // probing that the server refuses it
		if err := dial(cfg); err == nil {
			t.Errorf("TLS 1.2 with %s is accepted", tls.CipherSuiteName(c))
		}
	}
}
