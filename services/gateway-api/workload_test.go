package main

import (
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

// ADR-0052: with workload TLS, gateway-api presents its SVID to the owner and accepts only the
// owner it meant to reach.

func svidWorkload(t *testing.T, ca *workloadtest.CA, id string) *workload.Workload {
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

func TestASVS1_9_2GatewayCallsTheOwnerOverWorkloadTLS(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	engine := svidWorkload(t, ca, "spiffe://facepal.local/ns/cell-01/sa/transaction-engine")
	var reached int
	// Not httptest's TLS server: it would present its own certificate in place of the SVID.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	up := &http.Server{Handler: engine.Authorize(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		reached++
		w.WriteHeader(201)
	})), TLSConfig: engine.ServerTLS(), ReadHeaderTimeout: time.Second, ErrorLog: log.New(io.Discard, "", 0)}
	go func() { _ = up.ServeTLS(ln, "", "") }()
	t.Cleanup(func() { _ = up.Close() })
	upURL := "https://" + ln.Addr().String()

	r := newRig(t)
	gw := svidWorkload(t, ca, "spiffe://facepal.local/ns/cell-01/sa/gateway-api")
	r.gw.Workload = gw
	r.gw.Transport = gw.ContextTransport()
	r.gw.Resolve = func(string) string { return upURL }

	if w := r.do(call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail"}); w.Code != 201 || reached != 1 {
		t.Fatalf("to the engine: %d, reached %d", w.Code, reached)
	}
	// Were the read owned by notifications, a transaction engine answering there is refused.
	r.gw.Upstreams["getPaymentDetail"] = Upstream{Service: "notifications", Prefix: "/internal/gateway"}
	w := r.do(call{method: "GET", path: "/v1/payments/pay_1", op: "getPaymentDetail"})
	if w.Code != http.StatusBadGateway || reached != 1 {
		t.Fatalf("to a server that is not notifications: %d, reached %d", w.Code, reached)
	}
}
