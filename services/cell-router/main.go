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

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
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
	var att AttestationVerifier = RefuseAttestation{}
	if os.Getenv("ATTESTATION_MODE") == "stub" {
		att = StubAttestation{}
	}
	var jwt *JWTVerifier
	if u := os.Getenv("OAUTH_JWKS_URL"); u != "" {
		jwt = NewJWTVerifier(u, os.Getenv("OAUTH_ISSUER"), env("OAUTH_AUDIENCE", "facepal-api"))
	}
	h, err := NewRouter(Config{Tenants: ts, Specs: specs, Cells: cells, ServiceHost: serviceHost, Owners: owners, JWT: jwt, Attestation: att,
		Log: logging.New(os.Stdout, "cell-router")})
	if err != nil {
		return err
	}
	// Traffic and management (health) on separate ports: only the edge reaches the first.
	srv := &http.Server{Addr: ":" + env("PORT", "8080"), Handler: h, ReadHeaderTimeout: 5 * time.Second}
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
	if err := srv.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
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
