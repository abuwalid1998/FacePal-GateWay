package workload_test

import (
	"crypto/tls"
	"encoding/json"
	"io"
	"log"
	"log/slog"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

const td = "spiffe://facepal.local"

func id(t *testing.T, s string) workload.ID {
	t.Helper()
	v, ok := workload.ParseID(s)
	if !ok {
		t.Fatalf("not an ID: %s", s)
	}
	return v
}

func callers(t *testing.T) *workload.Callers {
	t.Helper()
	c, err := workload.LoadCallers()
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func TestASVS1_9_2SpiffeIDsOfFacePalsFormOnly(t *testing.T) {
	good := "spiffe://facepal.sandbox/ns/cell-01/sa/transaction-engine"
	if v, ok := workload.ParseID(good); !ok || v.String() != good {
		t.Fatalf("ParseID(%s) = %v, %v", good, v, ok)
	}
	for _, bad := range []string{
		"https://facepal.sandbox/ns/cell-01/sa/x", "spiffe://facepal.sandbox/ns/cell-01/sa/x/y",
		"spiffe://facepal.sandbox/ns/cell-01", "spiffe://u@facepal.sandbox/ns/a/sa/b",
		"spiffe://facepal.sandbox:443/ns/a/sa/b", "spiffe://facepal.sandbox/ns/a/sa/b?x=1",
		"spiffe://facepal.sandbox/ns/a/sa/b#f", "spiffe://facepal.sandbox/ns/A/sa/b",
		"spiffe://facepal.sandbox/ns/a%2Fb/sa/c", "spiffe://facepal.sandbox/sa/b/ns/a", "",
	} {
		if _, ok := workload.ParseID(bad); ok {
			t.Errorf("ParseID accepted %q", bad)
		}
	}
}

func TestASVS1_2_2CallersAreNamedByZoneAndCell(t *testing.T) {
	c := callers(t)
	engine := id(t, td+"/ns/cell-01/sa/transaction-engine")
	for _, tc := range []struct {
		path, caller string
		want         bool
	}{
		{"/internal/v1/payments", td + "/ns/cell-01/sa/payment-request", true},
		{"/internal/v1/payments", td + "/ns/cell-01/sa/merchant-api", false},
		{"/internal/v1/payments", td + "/ns/cell-02/sa/payment-request", false},
		{"/internal/v1/payments", "spiffe://facepal.prod/ns/cell-01/sa/payment-request", false},
		{"/internal/v1/card-results", td + "/ns/pci/sa/token-service", true},
		{"/internal/v1/card-results", td + "/ns/cell-01/sa/token-service", false},
		{"/v1/payments/p1", td + "/ns/edge/sa/cell-router", true},
		{"/internal/v1/bank-results", td + "/ns/cell-01/sa/payment-request", false},
		{"/internal/v1/not-in-the-file", td + "/ns/cell-01/sa/payment-request", false},
	} {
		if got := c.Allows(engine, tc.path, id(t, tc.caller)); got != tc.want {
			t.Errorf("%s from %s: %v, want %v", tc.path, tc.caller, got, tc.want)
		}
	}
	vault := id(t, td+"/ns/pci/sa/token-service")
	if !c.Allows(vault, "/internal/v1/cards", id(t, td+"/ns/cell-07/sa/fpid-vault")) {
		t.Error("the pci token service refuses a cell's FPID vault")
	}
	if c.Allows(vault, "/internal/v1/cards", id(t, td+"/ns/edge/sa/fpid-vault")) {
		t.Error("cell/fpid-vault matched a workload outside a cell")
	}
	if !c.Listed(engine, "/internal/v1/bank-results") || c.Listed(engine, "/internal/v1/nope") {
		t.Error("Listed")
	}
}

// W4-16 (ADR-0054): the risk models and the feature server run in the ml namespace and answer
// the risk engine of any cell, and nothing else; the engine names them by the ml namespace.
func TestASVS1_2_2TheMLZoneAnswersTheRiskEngineOfAnyCell(t *testing.T) {
	c := callers(t)
	model := id(t, td+"/ns/ml/sa/risk-model")
	for _, tc := range []struct {
		path, caller string
		want         bool
	}{
		{"/v2/models/facepal-risk/infer", td + "/ns/cell-01/sa/risk-engine", true},
		{"/v2/models/facepal-risk/infer", td + "/ns/cell-07/sa/risk-engine", true},
		{"/v2/models/facepal-risk", td + "/ns/cell-01/sa/risk-engine", true},
		{"/v2/models/facepal-risk/infer", td + "/ns/cell-01/sa/payment-request", false},
		{"/v2/models/facepal-risk/infer", td + "/ns/ml/sa/risk-engine", false},
		{"/v2/repository/models/facepal-risk/load", td + "/ns/cell-01/sa/risk-engine", false},
	} {
		if got := c.Allows(model, tc.path, id(t, tc.caller)); got != tc.want {
			t.Errorf("%s from %s: %v, want %v", tc.path, tc.caller, got, tc.want)
		}
	}
	feast := id(t, td+"/ns/ml/sa/feast-feature-server")
	if !c.Allows(feast, "/get-online-features", id(t, td+"/ns/cell-02/sa/risk-engine")) {
		t.Error("the feature server refuses a cell's risk engine")
	}
	w := &workload.Workload{Self: id(t, td+"/ns/cell-03/sa/risk-engine"), Callers: c}
	if got, err := w.IDFor("risk-model"); err != nil || got.String() != td+"/ns/ml/sa/risk-model" {
		t.Errorf("IDFor(risk-model) = %v, %v", got, err)
	}
}

func TestASVS1_2_2PathsMatchBySegment(t *testing.T) {
	for _, tc := range []struct {
		p, path string
		want    bool
	}{
		{"/v1/**", "/v1/payments/x", true},
		{"/v1/**", "/v1", false},
		{"/v1/**", "/v10/x", false},
		{"/a/*/c", "/a/b/c", true},
		{"/a/*/c", "/a//c", false},
		{"/a/*/c", "/a/b/b/c", false},
		{"/a", "/a/", false},
	} {
		if got := workload.Matches(tc.p, tc.path); got != tc.want {
			t.Errorf("Matches(%s, %s) = %v", tc.p, tc.path, got)
		}
	}
}

func TestASVS1_2_2AMalformedCallersFileIsRefused(t *testing.T) {
	for _, b := range []string{
		"services: {}",
		"services: {x: {zone: moon, paths: {/a: []}}}",
		"services: {x: {zone: cell, paths: {a: []}}}",
		"services: {x: {zone: cell, paths: {/a: [cell-01/y]}}}",
		"services: [",
	} {
		if _, err := workload.ParseCallers([]byte(b)); err == nil {
			t.Errorf("accepted %q", b)
		}
	}
}

// stack is a transaction engine in cell-01 serving on a real TLS port.
type stack struct {
	ca     *workloadtest.CA
	dir    string
	url    string
	server *workload.Workload
}

func newStack(t *testing.T, testCallers ...workload.ID) *stack {
	t.Helper()
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	s := &stack{ca: ca, dir: t.TempDir()}
	s.write(t, td+"/ns/cell-01/sa/transaction-engine")
	s.server, err = workload.New(s.dir, callers(t), testCallers)
	if err != nil {
		t.Fatal(err)
	}
	s.server.Log = slog.New(slog.NewTextHandler(io.Discard, nil))
	mux := http.NewServeMux()
	for _, p := range []string{"/internal/v1/payments", "/internal/v1/bank-results", "/internal/v1/not-in-the-file"} {
		mux.HandleFunc(p, func(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, "ok") })
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{Handler: s.server.Authorize(mux), TLSConfig: s.server.ServerTLS(), ReadHeaderTimeout: 5 * time.Second,
		ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = srv.ServeTLS(ln, "", "") }()
	t.Cleanup(func() { _ = srv.Close() })
	s.url = "https://" + ln.Addr().String()
	return s
}

func (s *stack) write(t *testing.T, spiffeID string) *big.Int {
	t.Helper()
	svid, err := s.ca.Issue(spiffeID)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.ca.Write(s.dir, svid); err != nil {
		t.Fatal(err)
	}
	return svid.Serial
}

// client is a workload with its own SVID from ca.
func (s *stack) client(t *testing.T, ca *workloadtest.CA, spiffeID string) *workload.Workload {
	t.Helper()
	dir := t.TempDir()
	svid, err := ca.Issue(spiffeID)
	if err != nil {
		t.Fatal(err)
	}
	if err := ca.Write(dir, svid); err != nil {
		t.Fatal(err)
	}
	w, err := workload.New(dir, callers(t), nil)
	if err != nil {
		t.Fatal(err)
	}
	return w
}

func get(t *testing.T, c *http.Client, url string) (int, string, error) {
	t.Helper()
	resp, err := c.Get(url)
	if err != nil {
		return 0, "", err
	}
	defer func() { _ = resp.Body.Close() }()
	b, _ := io.ReadAll(resp.Body)
	var p struct{ Code string }
	_ = json.Unmarshal(b, &p)
	return resp.StatusCode, p.Code, nil
}

func (s *stack) as(t *testing.T, spiffeID string) *http.Client {
	t.Helper()
	c, err := s.client(t, s.ca, spiffeID).Client("transaction-engine", 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func TestASVS1_2_2ANamedCallerIsAnsweredAndOthersAreRefused(t *testing.T) {
	s := newStack(t)
	for _, tc := range []struct {
		caller, path string
		status       int
		code         string
	}{
		{"/ns/cell-01/sa/payment-request", "/internal/v1/payments", 200, ""},
		{"/ns/cell-01/sa/merchant-api", "/internal/v1/payments", 403, "CALLER_NOT_ALLOWED"},
		{"/ns/cell-01/sa/payment-request", "/internal/v1/not-in-the-file", 403, "CALLER_NOT_ALLOWED"},
		{"/ns/cell-01/sa/payment-request", "/internal/v1/../v1/payments", 400, "INVALID_PATH"},
	} {
		status, code, err := get(t, s.as(t, td+tc.caller), s.url+tc.path)
		if err != nil || status != tc.status || code != tc.code {
			t.Errorf("%s %s: %d %s %v, want %d %s", tc.caller, tc.path, status, code, err, tc.status, tc.code)
		}
	}
}

func TestASVS1_2_2TheSameServiceInAnotherCellIsRefused(t *testing.T) {
	s := newStack(t)
	// A cell-02 client expects its own cell's engine, so it is built to expect cell-01's here.
	w := s.client(t, s.ca, td+"/ns/cell-02/sa/payment-request")
	want := id(t, td+"/ns/cell-01/sa/transaction-engine")
	c := &http.Client{Transport: w.TransportTo(func(*http.Request) (workload.ID, error) { return want, nil })}
	if status, code, err := get(t, c, s.url+"/internal/v1/payments"); err != nil || status != 403 || code != "CALLER_NOT_ALLOWED" {
		t.Fatalf("%d %s %v", status, code, err)
	}
}

func TestASVS9_2_2ConnectionsWithoutAWorkloadSVIDFail(t *testing.T) {
	s := newStack(t)
	insecure := &tls.Config{InsecureSkipVerify: true, MinVersion: tls.VersionTLS12} //nolint:gosec // the test client
	if _, _, err := get(t, &http.Client{Transport: &http.Transport{TLSClientConfig: insecure}}, s.url+"/internal/v1/payments"); err == nil {
		t.Error("a client without a certificate was answered")
	}
	other, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	w := s.client(t, other, td+"/ns/cell-01/sa/payment-request")
	// The stranger trusts only its own CA, so it would refuse the server too; give it the server's ID.
	c := &http.Client{Transport: w.TransportTo(func(*http.Request) (workload.ID, error) { return s.server.Self, nil })}
	if _, _, err := get(t, c, s.url+"/internal/v1/payments"); err == nil {
		t.Error("a certificate from another CA was answered")
	}
}

func TestASVS9_1_2TLS1_2IsRefused(t *testing.T) {
	s := newStack(t)
	cfg := &tls.Config{InsecureSkipVerify: true, MaxVersion: tls.VersionTLS12} //nolint:gosec // the test client
	conn, err := tls.Dial("tcp", strings.TrimPrefix(s.url, "https://"), cfg)
	if err == nil {
		_ = conn.Close()
		t.Fatal("a TLS 1.2 handshake succeeded")
	}
}

func TestASVS9_2_2PlainHTTPIsNotServed(t *testing.T) {
	s := newStack(t)
	status, _, err := get(t, http.DefaultClient, "http://"+strings.TrimPrefix(s.url, "https://")+"/internal/v1/payments")
	if err == nil && status != http.StatusBadRequest {
		t.Fatalf("plain HTTP answered %d", status)
	}
}

func TestASVS1_9_2AClientAcceptsOnlyTheServerItMeansToCall(t *testing.T) {
	s := newStack(t)
	w := s.client(t, s.ca, td+"/ns/cell-01/sa/payment-request")
	c, err := w.Client("trust-engine", 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := get(t, c, s.url+"/internal/v1/payments"); err == nil || !strings.Contains(err.Error(), "expected") {
		t.Fatalf("a client for the trust engine accepted the transaction engine: %v", err)
	}
	ok, err := w.Client("transaction-engine", 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := get(t, ok, "http://"+strings.TrimPrefix(s.url, "https://")+"/internal/v1/payments"); err == nil {
		t.Fatal("a workload TLS client sent a plain HTTP request")
	}
}

func TestASVS1_9_2IDsForCellAndOtherZones(t *testing.T) {
	s := newStack(t)
	w := s.client(t, s.ca, td+"/ns/cell-03/sa/fpid-vault")
	for svc, want := range map[string]string{"trust-engine": "/ns/cell-03/sa/trust-engine", "token-service": "/ns/pci/sa/token-service"} {
		got, err := w.IDFor(svc)
		if err != nil || got.String() != td+want {
			t.Errorf("IDFor(%s) = %v, %v", svc, got, err)
		}
	}
	router := s.client(t, s.ca, td+"/ns/edge/sa/cell-router")
	if _, err := router.IDFor("transaction-engine"); err == nil {
		t.Error("the edge named a cell service without a cell")
	}
	if got, err := router.IDIn("transaction-engine", "cell-02"); err != nil || got.Namespace != "cell-02" {
		t.Errorf("IDIn = %v, %v", got, err)
	}
	if _, err := router.IDIn("token-service", "cell-02"); err == nil {
		t.Error("the token service was placed in a cell")
	}
	if _, err := w.IDFor("no-such-service"); err == nil {
		t.Error("an unknown service was named")
	}
}

func TestASVS1_2_2TheLocalTestRunnerReachesListedPathsOnly(t *testing.T) {
	runner := id(t, td+"/ns/e2e/sa/e2e-runner")
	s := newStack(t, runner)
	w := s.client(t, s.ca, runner.String())
	engine, err := w.IDIn("transaction-engine", "cell-01") // the runner is in no cell, so it names one
	if err != nil {
		t.Fatal(err)
	}
	c := &http.Client{Transport: w.TransportTo(func(*http.Request) (workload.ID, error) { return engine, nil })}
	for path, want := range map[string]int{"/internal/v1/bank-results": 200, "/internal/v1/payments": 200, "/internal/v1/not-in-the-file": 403} {
		if status, _, err := get(t, c, s.url+path); err != nil || status != want {
			t.Errorf("%s: %d %v, want %d", path, status, err, want)
		}
	}
}

func TestASVS1_2_2TestCallersAreRefusedOutsideTheLocalTrustDomain(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.sandbox")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	svid, _ := ca.Issue("spiffe://facepal.sandbox/ns/cell-01/sa/transaction-engine")
	if err := ca.Write(dir, svid); err != nil {
		t.Fatal(err)
	}
	env := map[string]string{"WORKLOAD_TLS_DIR": dir, "WORKLOAD_TEST_CALLERS": "spiffe://facepal.sandbox/ns/e2e/sa/e2e-runner"}
	if _, err := workload.FromEnv(func(k string) string { return env[k] }); err == nil {
		t.Fatal("test callers were accepted in facepal.sandbox")
	}
	env["WORKLOAD_TEST_CALLERS"] = ""
	w, err := workload.FromEnv(func(k string) string { return env[k] })
	if err != nil || w.Self.Namespace != "cell-01" {
		t.Fatalf("FromEnv = %v, %v", w, err)
	}
}

func TestWithoutWorkloadTLSServicesBehaveAsBefore(t *testing.T) {
	w, err := workload.FromEnv(func(string) string { return "" })
	if err != nil || w != nil || w.Enabled() {
		t.Fatalf("FromEnv with no directory = %v, %v", w, err)
	}
	h := http.HandlerFunc(func(http.ResponseWriter, *http.Request) {})
	if got := w.Authorize(h); got == nil {
		t.Fatal("Authorize")
	}
	if _, err := w.Client("transaction-engine", time.Second); err != nil {
		t.Fatal(err)
	}
}

func TestASVS2_10_1ARotatedSVIDIsServedWithoutARestart(t *testing.T) {
	s := newStack(t)
	served := func() *big.Int {
		w := s.client(t, s.ca, td+"/ns/cell-01/sa/payment-request")
		c, _ := w.Client("transaction-engine", 5*time.Second)
		resp, err := c.Get(s.url + "/internal/v1/payments")
		if err != nil {
			t.Fatal(err)
		}
		defer func() { _ = resp.Body.Close() }()
		return resp.TLS.PeerCertificates[0].SerialNumber
	}
	before := served()
	next := s.write(t, td+"/ns/cell-01/sa/transaction-engine")
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if got := served(); got.Cmp(next) == 0 {
			return
		} else if got.Cmp(before) != 0 {
			t.Fatalf("served serial %v is neither the old nor the new SVID", got)
		}
		time.Sleep(100 * time.Millisecond)
	}
	t.Fatal("the rotated SVID was not served")
}

func TestASVS2_10_1ASVIDForAnotherWorkloadIsNotTakenUp(t *testing.T) {
	s := newStack(t)
	s.write(t, td+"/ns/cell-01/sa/merchant-api")
	time.Sleep(300 * time.Millisecond)
	w := s.client(t, s.ca, td+"/ns/cell-01/sa/payment-request")
	c, _ := w.Client("transaction-engine", 5*time.Second)
	if status, _, err := get(t, c, s.url+"/internal/v1/payments"); err != nil || status != 200 {
		t.Fatalf("after a wrong SVID was written the server answered %d %v", status, err)
	}
}

func TestASVS1_9_2ARouterNamesTheServerForEachRequest(t *testing.T) {
	s := newStack(t)
	w := s.client(t, s.ca, td+"/ns/cell-01/sa/payment-request")
	c := &http.Client{Transport: w.ContextTransport()}
	if _, _, err := get(t, c, s.url+"/internal/v1/payments"); err == nil {
		t.Fatal("a request with no expected server was sent")
	}
	for svc, ok := range map[string]bool{"transaction-engine": true, "trust-engine": false} {
		want, _ := w.IDFor(svc)
		req, _ := http.NewRequestWithContext(workload.WithServer(t.Context(), want), http.MethodGet, s.url+"/internal/v1/payments", nil)
		resp, err := c.Do(req)
		if err == nil {
			_ = resp.Body.Close()
		}
		if (err == nil) != ok {
			t.Errorf("expecting %s: %v", svc, err)
		}
	}
	var nilW *workload.Workload
	if _, ok := nilW.ContextTransport().(*http.Transport); !ok {
		t.Error("without workload TLS the transport is not plain")
	}
}

// make e2e's runner calls the services directly as a test caller (ADR-0052): StackTransport
// checks each named server and leaves any other URL alone.
func TestASVS1_2_2TheStackRunnerChecksEachNamedServer(t *testing.T) {
	s := newStack(t, id(t, td+"/ns/e2e/sa/e2e-runner"))
	dir := t.TempDir()
	runner, err := s.ca.Issue(td + "/ns/e2e/sa/e2e-runner")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.ca.Write(dir, runner); err != nil {
		t.Fatal(err)
	}
	host := strings.TrimPrefix(s.url, "https://")
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = io.WriteString(w, "plain") }))
	t.Cleanup(plain.Close)
	for _, tc := range []struct {
		name, servers, url string
		ok                 bool
	}{
		{"named server", host + "=" + td + "/ns/cell-01/sa/transaction-engine", s.url + "/internal/v1/payments", true},
		{"wrong server", host + "=" + td + "/ns/cell-01/sa/trust-engine", s.url + "/internal/v1/payments", false},
		{"unnamed https host", "", s.url + "/internal/v1/payments", false},
		{"plain URL", host + "=" + td + "/ns/cell-01/sa/transaction-engine", plain.URL, true},
	} {
		tr, err := workloadtest.StackTransport(dir, tc.servers)
		if err != nil {
			t.Fatal(err)
		}
		status, _, err := get(t, &http.Client{Transport: tr, Timeout: 5 * time.Second}, tc.url)
		if ok := err == nil && status == 200; ok != tc.ok {
			t.Errorf("%s: %d %v", tc.name, status, err)
		}
	}
	if _, err := workloadtest.StackTransport(dir, "127.0.0.1:1=not-an-id"); err == nil {
		t.Error("a server list with a bad ID was taken")
	}
	if tr, err := workloadtest.StackTransport("", ""); err != nil || tr != http.DefaultTransport {
		t.Errorf("without a directory the transport is not the default: %v", err)
	}
}
