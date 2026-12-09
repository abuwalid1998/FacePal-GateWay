package main

import (
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

// Config is everything the router needs; main.go builds it from files and the environment.
type Config struct {
	Tenants     []tenants.Tenant
	Specs       map[string]*Spec    // by API name: payment-v1, merchant-v1, gateway-v1
	Cells       map[string]*url.URL // cell name -> base URL of the cell's ingress
	JWT         *JWTVerifier
	Attestation AttestationVerifier
	Now         func() time.Time
	Log         *slog.Logger
}

// Headers the router sets for the cell. Any copy arriving from outside is removed first.
var identityHeaders = []string{
	"X-FacePal-Tenant", "X-FacePal-Cell", "X-FacePal-Caller", "X-FacePal-Client", "X-FacePal-Operation",
}

// Credentials that stop at the edge: the cell trusts the identity headers over mTLS (SPIFFE).
var edgeOnlyHeaders = []string{"Authorization", "X-Forwarded-Client-Cert", "X-FacePal-App-Attestation", "X-FacePal-API"}

type router struct {
	cfg       Config
	byID      map[string]tenants.Tenant
	bySubject map[string]string
	byClient  map[string]string
	limiter   *Limiter
	proxies   map[string]*httputil.ReverseProxy
}

type identity struct {
	caller, tenant, client string
}

type refusal struct {
	status       int
	code, detail string
}

func (r *refusal) Error() string { return r.code }

func refuse(status int, code, detail string) *refusal { return &refusal{status, code, detail} }

// NewRouter checks the configuration and returns the edge handler.
func NewRouter(cfg Config) (http.Handler, error) {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.Attestation == nil {
		cfg.Attestation = RefuseAttestation{}
	}
	rt := &router{cfg: cfg, byID: map[string]tenants.Tenant{}, bySubject: map[string]string{},
		byClient: map[string]string{}, limiter: NewLimiter(cfg.Tenants), proxies: map[string]*httputil.ReverseProxy{}}
	for _, t := range cfg.Tenants {
		if _, ok := cfg.Cells[t.Cell]; !ok {
			return nil, fmt.Errorf("tenant %s is in cell %s, which has no address", t.ID, t.Cell)
		}
		rt.byID[t.ID] = t
		for _, s := range t.Clients.MTLSSubjects {
			rt.bySubject[s] = t.ID
		}
		for _, c := range t.Clients.OAuthClientIDs {
			rt.byClient[c] = t.ID
		}
	}
	for name, u := range cfg.Cells {
		cell := name
		p := httputil.NewSingleHostReverseProxy(u)
		p.ErrorHandler = func(w http.ResponseWriter, r *http.Request, err error) {
			cfg.Log.ErrorContext(r.Context(), "cell unreachable", "cell", cell, "error", err)
			httpkit.Problem(w, http.StatusBadGateway, "CELL_UNAVAILABLE", "The tenant's cell did not answer; retry with the same Idempotency-Key.")
		}
		rt.proxies[cell] = p
	}
	return httpkit.Chain(http.HandlerFunc(rt.serve), httpkit.Trace), nil
}

func (rt *router) serve(w http.ResponseWriter, r *http.Request) {
	op, id, err := rt.admit(r)
	if err != nil {
		var rl *rateLimited
		if errors.As(err, &rl) {
			w.Header().Set("Retry-After", strconv.Itoa(rl.retryAfter))
			rt.cfg.Log.InfoContext(r.Context(), "rate limited", "tenant", id.tenant)
			httpkit.Problem(w, http.StatusTooManyRequests, "RATE_LIMITED", "Too many requests for this bank; retry after the Retry-After delay.")
			return
		}
		var rf *refusal
		if !errors.As(err, &rf) {
			rf = refuse(http.StatusInternalServerError, "INTERNAL", "")
		}
		if rf.status == http.StatusUnauthorized {
			w.Header().Set("WWW-Authenticate", `Bearer realm="facepal"`)
		}
		rt.cfg.Log.InfoContext(r.Context(), "refused", "code", rf.code, "status", rf.status,
			"api", r.Header.Get("X-FacePal-API"), "method", r.Method, "path", r.URL.Path)
		httpkit.Problem(w, rf.status, rf.code, rf.detail)
		return
	}
	cell := rt.byID[id.tenant].Cell
	for _, h := range edgeOnlyHeaders {
		r.Header.Del(h)
	}
	r.Header.Set("X-FacePal-Tenant", id.tenant)
	r.Header.Set("X-FacePal-Cell", cell)
	r.Header.Set("X-FacePal-Caller", id.caller)
	r.Header.Set("X-FacePal-Client", id.client)
	if op != nil {
		r.Header.Set("X-FacePal-Operation", op.ID)
	}
	rt.proxies[cell].ServeHTTP(w, r)
}

// admit runs the checks in a fixed order: route, identity, permission, tenant state, write
// rules, rate limit. Nothing reaches a cell unless all pass.
func (rt *router) admit(r *http.Request) (*Op, identity, error) {
	var id identity
	for _, h := range identityHeaders {
		r.Header.Del(h)
	}
	spec := rt.cfg.Specs[r.Header.Get("X-FacePal-API")]
	if spec == nil {
		return nil, id, refuse(http.StatusNotFound, "ROUTE_UNKNOWN", "No such API.")
	}
	op, pathKnown := spec.Match(r.Method, r.URL.Path)
	if op == nil {
		if pathKnown {
			return nil, id, refuse(http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "This path does not take that method.")
		}
		return nil, id, refuse(http.StatusNotFound, "ROUTE_UNKNOWN", "This path is not in the contract.")
	}
	id, err := rt.identify(r, op)
	if err != nil {
		return nil, id, err
	}
	if !allowed(spec.Name, op, id.caller) {
		return nil, id, refuse(http.StatusForbidden, "OPERATION_NOT_ALLOWED", "This caller may not use this operation.")
	}
	if id.caller == CallerNone {
		// Public operation: route to the first cell deterministically (every cell serves it).
		id.tenant = rt.cfg.Tenants[0].ID
		return op, id, nil
	}
	t, ok := rt.byID[id.tenant]
	switch {
	case !ok:
		return nil, id, refuse(http.StatusForbidden, "CLIENT_UNKNOWN", "This client belongs to no bank.")
	case t.Suspended:
		return nil, id, refuse(http.StatusForbidden, "TENANT_SUSPENDED", "This bank's FacePal service is suspended.")
	}
	switch r.Method {
	case http.MethodPost, http.MethodPut, http.MethodPatch, http.MethodDelete:
		if k := r.Header.Get("Idempotency-Key"); k == "" || len(k) > 255 {
			return nil, id, refuse(http.StatusBadRequest, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key header is required.")
		}
	}
	if ok, retry := rt.limiter.Allow(id.tenant, rt.cfg.Now()); !ok {
		return nil, id, &rateLimited{retry}
	}
	return op, id, nil
}

type rateLimited struct{ retryAfter int }

func (e *rateLimited) Error() string { return "RATE_LIMITED" }

func (rt *router) identify(r *http.Request, op *Op) (identity, error) {
	if xfcc := r.Header.Get("X-Forwarded-Client-Cert"); xfcc != "" {
		subject := subjectFromXFCC(xfcc)
		tenant, ok := rt.bySubject[subject]
		if !ok {
			return identity{}, refuse(http.StatusForbidden, "CERTIFICATE_UNKNOWN", "The client certificate is not registered to a bank.")
		}
		return identity{CallerMTLS, tenant, subject}, nil
	}
	if auth := r.Header.Get("Authorization"); auth != "" {
		token, ok := strings.CutPrefix(auth, "Bearer ")
		if !ok || rt.cfg.JWT == nil {
			return identity{}, refuse(http.StatusUnauthorized, "TOKEN_INVALID", "Use a Bearer access token.")
		}
		claims, err := rt.cfg.JWT.Verify(token, rt.cfg.Now())
		if err != nil {
			return identity{}, refuse(http.StatusUnauthorized, "TOKEN_INVALID", "The access token is not valid.")
		}
		tenant, ok := rt.byClient[claims.Client()]
		if !ok {
			return identity{}, refuse(http.StatusForbidden, "CLIENT_UNKNOWN", "This client belongs to no bank.")
		}
		return identity{CallerOAuth, tenant, claims.Client()}, nil
	}
	if att := r.Header.Get("X-FacePal-App-Attestation"); att != "" {
		tenant, install, err := rt.cfg.Attestation.Verify(att)
		if err != nil {
			return identity{}, refuse(http.StatusUnauthorized, "ATTESTATION_INVALID", "The app attestation was not accepted.")
		}
		return identity{CallerPhone, tenant, install}, nil
	}
	if op.Public {
		return identity{caller: CallerNone}, nil
	}
	return identity{}, refuse(http.StatusUnauthorized, "UNAUTHENTICATED", "Credentials are required.")
}
