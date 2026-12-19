// Command cell-router is FacePal's edge router (component 07, stage G). Envoy Gateway terminates
// TLS and mTLS in front of it; the router identifies the caller, checks the operation against
// the contracts, applies the tenant's rate limit and forwards to the tenant's cell.
package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

func main() {
	log := logging.New(os.Stdout, "cell-router")
	if err := run(log); err != nil {
		log.Error("cell-router stopped", "error", err)
		os.Exit(1)
	}
}

func run(log interface {
	Info(string, ...any)
}) error {
	ts, err := tenants.Load(env("TENANTS_DIR", "tenants"))
	if err != nil {
		return err
	}
	specs, err := LoadSpecs(env("CONTRACTS_DIR", "contracts/openapi"))
	if err != nil {
		return err
	}
	cells, err := parseCells(os.Getenv("CELL_URLS"))
	if err != nil {
		return err
	}
	var owners Owners
	serviceHost := os.Getenv("SERVICE_HOST")
	if serviceHost != "" {
		if owners, err = LoadOwners(env("OWNERS_FILE", "services/cell-router/owners.yaml"), specs); err != nil {
			return err
		}
	}
	// ADR-0052: with WORKLOAD_TLS_DIR the router presents its SVID to each cell and accepts only
	// the operation's owner, or the FPID vault, of the tenant's cell. ADR-0053: it also serves
	// mutual TLS itself and answers only the edge's Envoy.
	wl, err := workload.FromEnv(os.Getenv)
	if err != nil {
		return err
	}
	att, err := attestation(os.Getenv("ATTESTATION_MODE"), ts, cells, serviceHost, os.Getenv("DEVICE_DIRECTORY_URLS"), wl)
	if err != nil {
		return err
	}
	var jwt *JWTVerifier
	if u := os.Getenv("OAUTH_JWKS_URL"); u != "" {
		jwt = NewJWTVerifier(u, os.Getenv("OAUTH_ISSUER"), env("OAUTH_AUDIENCE", "facepal-api"))
	}
	h, err := NewRouter(Config{Tenants: ts, Specs: specs, Cells: cells, ServiceHost: serviceHost, Owners: owners, JWT: jwt, Attestation: att, Workload: wl,
		Log: logging.New(os.Stdout, "cell-router")})
	if err != nil {
		return err
	}
	// Traffic and management (health) on separate ports: only the edge reaches the first.
	srv := apiServer(":"+env("PORT", "8080"), h, wl)
	mgmt := http.NewServeMux()
	ok := func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte("ok")) }
	mgmt.HandleFunc("GET /healthz", ok)
	mgmt.HandleFunc("GET /readyz", ok)
	mgmtSrv := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "8081"), Handler: mgmt, ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmtSrv.ListenAndServe() }()

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	go func() {
		<-ctx.Done()
		shutdown, cancel := context.WithTimeout(context.Background(), 20*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdown)
		_ = mgmtSrv.Shutdown(shutdown)
	}()
	log.Info("listening", "addr", srv.Addr, "tenants", len(ts), "cells", len(cells), "attestation", os.Getenv("ATTESTATION_MODE"))
	if err := wl.Serve(srv); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}

// apiServer is the traffic port. With workload TLS (ADR-0053, finding W4-15) it is mutual TLS
// and answers only the callers contracts/callers.yaml names for the router: the edge's Envoy,
// whose X-Forwarded-Client-Cert and X-FacePal-API the router trusts. Harden stays outermost, so
// refusals carry the same headers and body limit as answers.
func apiServer(addr string, h http.Handler, wl *workload.Workload) *http.Server {
	srv := &http.Server{Addr: addr, Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(wl.Authorize(h)), ReadHeaderTimeout: 5 * time.Second}
	if wl.Enabled() {
		srv.TLSConfig = wl.ServerTLS()
	}
	return srv
}

// parseCells reads "cell-01=http://a:8080,cell-02=http://b:8080".
func parseCells(s string) (map[string]*url.URL, error) {
	out := map[string]*url.URL{}
	for _, pair := range strings.Split(s, ",") {
		if pair = strings.TrimSpace(pair); pair == "" {
			continue
		}
		name, raw, ok := strings.Cut(pair, "=")
		u, err := url.Parse(raw)
		if !ok || err != nil || u.Host == "" {
			return nil, fmt.Errorf("CELL_URLS: bad entry %q", pair)
		}
		out[name] = u
	}
	if len(out) == 0 {
		return nil, errors.New("CELL_URLS is empty")
	}
	return out, nil
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

// attestation picks how phones are authenticated (ADR-0020). "device" (the default) checks device
// proofs against each cell's FPID vault: DEVICE_DIRECTORY_URLS ("cell-01=http://...,cell-02=...")
// or, without it, the fpid-vault service in SERVICE_HOST. "stub" is for local tests only.
func attestation(mode string, ts []tenants.Tenant, cells map[string]*url.URL, serviceHost, urls string, wl *workload.Workload) (AttestationVerifier, error) {
	switch mode {
	case "stub":
		return StubAttestation{}, nil
	case "", "device":
	default:
		return nil, fmt.Errorf("ATTESTATION_MODE %q is not stub or device", mode)
	}
	vaults := map[string]*url.URL{}
	if urls != "" {
		parsed, err := parseCells(urls)
		if err != nil {
			return nil, fmt.Errorf("DEVICE_DIRECTORY_URLS: %w", err)
		}
		vaults = parsed
	} else if serviceHost != "" {
		for cell := range cells {
			host := strings.NewReplacer("{service}", "fpid-vault", "{cell}", cell).Replace(serviceHost)
			scheme := "http"
			if wl.Enabled() {
				scheme = "https"
			}
			vaults[cell] = &url.URL{Scheme: scheme, Host: host}
		}
	} else {
		return RefuseAttestation{}, nil
	}
	cellOf := map[string]string{}
	for _, t := range ts {
		cellOf[t.ID] = t.Cell
	}
	dir := &HTTPDeviceDirectory{
		Base: func(tenant string) (*url.URL, bool) {
			u, ok := vaults[cellOf[tenant]]
			return u, ok
		},
		Client: &http.Client{Timeout: 2 * time.Second},
		TTL:    10 * time.Second,
		Now:    time.Now,
	}
	if wl.Enabled() {
		dir.Client.Transport = wl.ContextTransport()
		dir.Server = func(tenant string) (workload.ID, error) { return wl.IDIn("fpid-vault", cellOf[tenant]) }
	}
	return &DeviceProof{Directory: dir, Now: time.Now}, nil
}
