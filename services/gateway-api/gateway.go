package main

import (
	"bytes"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"

	"github.com/abuwalid1998/facepal-gateway/libs/go/actor"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

// Upstream is the cell service that serves an operation after the gateway has checked it, and
// the prefix put before the gateway-v1 path there ("" keeps the path, e.g. /v1/payments/...).
// Paths gives another service for some exact gateway-v1 paths of the operation (getReportData:
// the lakehouse reports come from the reconciliation service, ADR-0039); any other path, the
// same path with a trailing slash included, goes to Service.
type Upstream struct {
	Service string            `yaml:"service"`
	Prefix  string            `yaml:"prefix"`
	Paths   map[string]string `yaml:"paths"`
}

// For is the upstream that serves this gateway-v1 path.
func (u Upstream) For(path string) Upstream {
	if s, ok := u.Paths[path]; ok {
		return Upstream{Service: s, Prefix: u.Prefix}
	}
	return Upstream{Service: u.Service, Prefix: u.Prefix}
}

// Gateway is gateway-v1's front door in a cell (ADR-0026). The cell router has already
// authenticated the OAuth client, matched the operation and set X-FacePal-Tenant, -Caller,
// -Client and -Operation (stripping any the caller sent). The gateway then:
//  1. accepts only the bank's own dashboard client (tenant file dashboard.client_id), and for the
//     reads in pilotReads FacePal's pilot reports client (operations.reports_client_id, ADR-0087);
//  2. for an action, verifies X-FacePal-Actor and that its standard role may make the
//     operation; for a money-moving action, X-FacePal-Checker and that its role may check it
//     (where the operation's checker is optional, whenever one is sent: ADR-0042);
//  3. forwards to the owning service with the verified identities in plain headers
//     (X-FacePal-Actor-Sub/-Role/-Base, X-FacePal-Checker-Sub/-Role/-Base), never the JWS.
type Gateway struct {
	Cell      string
	Tenants   map[string]tenants.Tenant
	Verifier  *actor.Verifier
	Ops       map[string]Operation
	Upstreams map[string]Upstream
	// Resolve gives a service's base URL in this cell, e.g. http://notifications.cell-01:8080.
	Resolve   func(service string) string
	Transport http.RoundTripper
	// Workload, when on (ADR-0052), names the owner each forward must reach; Transport is then
	// its ContextTransport.
	Workload *workload.Workload
	Log      *slog.Logger
}

const maxBody = 1 << 20

var identityHeaders = []string{
	"X-FacePal-Actor-Sub", "X-FacePal-Actor-Role", "X-FacePal-Actor-Base",
	"X-FacePal-Checker-Sub", "X-FacePal-Checker-Role", "X-FacePal-Checker-Base",
}

func (g *Gateway) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	for _, h := range identityHeaders {
		r.Header.Del(h) // only the gateway sets these
	}
	opID := r.Header.Get("X-FacePal-Operation")
	op, ok := g.Ops[opID]
	if !ok {
		httpkit.Problem(w, http.StatusNotFound, "UNKNOWN_OPERATION", "not a gateway-v1 operation")
		return
	}
	tenant, ok := g.Tenants[r.Header.Get("X-FacePal-Tenant")]
	if !ok {
		httpkit.Problem(w, http.StatusForbidden, "UNKNOWN_TENANT", "no such bank")
		return
	}
	if tenant.Cell != g.Cell {
		httpkit.Problem(w, http.StatusMisdirectedRequest, "WRONG_CELL", "this bank is served by another cell")
		return
	}
	if !accepted(r, tenant, opID, op) {
		httpkit.Problem(w, http.StatusForbidden, "NOT_THE_DASHBOARD_CLIENT", "gateway-v1 is for the bank's dashboard only")
		return
	}
	if op.Actor {
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
		if err != nil {
			httpkit.Problem(w, http.StatusRequestEntityTooLarge, "BODY_TOO_LARGE", "at most 1 MiB")
			return
		}
		r.Body = io.NopCloser(bytes.NewReader(body))
		if !g.checkActors(w, r, tenant.ID, opID, op, body) {
			return
		}
	}
	r.Header.Del("X-FacePal-Actor")
	r.Header.Del("X-FacePal-Checker")
	up, ok := g.Upstreams[opID]
	if !ok {
		httpkit.Problem(w, http.StatusNotImplemented, "OPERATION_NOT_AVAILABLE", "this operation is not served yet")
		return
	}
	g.forward(w, r, up.For(r.URL.Path))
}

// pilotReads is what the daily pilot summary reads (ops/pilot, ADR-0057, ADR-0087): aggregates and
// the rollout, by exact path. Nothing about one payment, customer, merchant or fraud case.
var pilotReads = map[string]string{
	"/v1/reports/RP-01": "getReportData", "/v1/reports/RP-03": "getReportData", "/v1/reports/RP-05": "getReportData",
	"/v1/reports/RP-09": "getReportData", "/v1/reports/RP-10": "getReportData", "/v1/reports/RP-11": "getReportData",
	"/v1/reports/RP-16": "getReportData", "/v1/reports/RP-17": "getReportData", "/v1/reports/RP-30": "getReportData",
	"/v1/sdk/settings": "getSdkSettings",
}

func accepted(r *http.Request, t tenants.Tenant, opID string, op Operation) bool {
	client := r.Header.Get("X-FacePal-Client")
	if client == "" || r.Header.Get("X-FacePal-Caller") != "oauth" {
		return false
	}
	if client == t.Dashboard.ClientID {
		return true
	}
	return client == t.Operations.ReportsClientID && !op.Actor && r.Method == http.MethodGet && pilotReads[r.URL.Path] == opID
}

func (g *Gateway) checkActors(w http.ResponseWriter, r *http.Request, tenant, opID string, op Operation, body []byte) bool {
	ctx := r.Context()
	if len(op.Makers) == 0 {
		httpkit.Problem(w, http.StatusForbidden, "OPERATION_NOT_PERMITTED", "no dashboard role may do this yet")
		return false
	}
	a, err := g.Verifier.Actor(ctx, tenant, opID, r.Header.Get("X-FacePal-Actor"))
	if err != nil {
		return g.refuse(w, r, err)
	}
	if !contains(op.Makers, a.Base) {
		httpkit.Problem(w, http.StatusForbidden, "ROLE_NOT_PERMITTED", "this role may not do this")
		return false
	}
	r.Header.Set("X-FacePal-Actor-Sub", a.Sub)
	r.Header.Set("X-FacePal-Actor-Role", a.Role)
	r.Header.Set("X-FacePal-Actor-Base", a.Base)
	if !op.Checker || (op.CheckerOptional && r.Header.Get("X-FacePal-Checker") == "") {
		return true
	}
	c, err := g.Verifier.Checker(ctx, tenant, opID, r.Header.Get("X-FacePal-Checker"), a, r.Header.Get("Idempotency-Key"), body)
	if err != nil {
		return g.refuse(w, r, err)
	}
	if !contains(op.Checkers, c.Base) {
		httpkit.Problem(w, http.StatusForbidden, "CHECKER_ROLE_NOT_PERMITTED", "this role may not approve this")
		return false
	}
	r.Header.Set("X-FacePal-Checker-Sub", c.Sub)
	r.Header.Set("X-FacePal-Checker-Role", c.Role)
	r.Header.Set("X-FacePal-Checker-Base", c.Base)
	return true
}

func (g *Gateway) refuse(w http.ResponseWriter, r *http.Request, err error) bool {
	var e *actor.Error
	if errors.As(err, &e) {
		// The code only: the header itself is never logged.
		g.Log.WarnContext(r.Context(), "acting user refused", "code", e.Code, "operation", r.Header.Get("X-FacePal-Operation"))
		httpkit.Problem(w, http.StatusForbidden, e.Code, "the signed acting user was not accepted")
		return false
	}
	g.Log.ErrorContext(r.Context(), "replay store", "error", err.Error())
	httpkit.Problem(w, http.StatusServiceUnavailable, "GATEWAY_UNAVAILABLE", "try again with the same Idempotency-Key")
	return false
}

func (g *Gateway) forward(w http.ResponseWriter, r *http.Request, up Upstream) {
	base, err := url.Parse(g.Resolve(up.Service))
	if err != nil {
		httpkit.Problem(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "the owning service is not reachable")
		return
	}
	if g.Workload.Enabled() {
		owner, err := g.Workload.IDFor(up.Service)
		if err != nil {
			g.Log.ErrorContext(r.Context(), "upstream", "service", up.Service, "error", err.Error())
			httpkit.Problem(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "the owning service is not reachable")
			return
		}
		r = r.WithContext(workload.WithServer(r.Context(), owner))
	}
	proxy := &httputil.ReverseProxy{
		Rewrite: func(pr *httputil.ProxyRequest) {
			pr.Out.URL.Scheme = base.Scheme
			pr.Out.URL.Host = base.Host
			pr.Out.URL.Path = strings.TrimRight(up.Prefix, "/") + pr.In.URL.Path
			pr.Out.URL.RawPath = ""
			pr.Out.Host = base.Host
			pr.Out.Header.Del("Authorization")
		},
		Transport: g.Transport,
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			g.Log.ErrorContext(r.Context(), "upstream", "service", up.Service, "error", err.Error())
			httpkit.Problem(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "the owning service did not answer")
		},
	}
	proxy.ServeHTTP(w, r)
}
