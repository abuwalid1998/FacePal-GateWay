// Command edge stands in for the edge in the end-to-end run (make e2e): Envoy Gateway's mTLS
// listener in front of the real cell router, and the cell's service routing behind it. Local
// only; production uses platform/edge.
//
//	front  TLS on FRONT_ADDR; verifies client certificates against CA_FILE and passes the subject
//	       to the cell router as Envoy does (X-Forwarded-Client-Cert), with X-FacePal-API: payment-v1.
//	cell   HTTP on CELL_ADDR; sends each request the router forwards to the service that owns its
//	       operation (X-FacePal-Operation, services/cell-router/owners.yaml), SERVICE_URLS
//	       "transaction-engine=http://127.0.0.1:8098,...".
package main

import (
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"time"

	"gopkg.in/yaml.v3"
)

func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, "edge:", err)
		os.Exit(1)
	}
}

func run() error {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	caPEM, err := os.ReadFile(os.Getenv("CA_FILE"))
	if err != nil {
		return err
	}
	cas := x509.NewCertPool()
	if !cas.AppendCertsFromPEM(caPEM) {
		return fmt.Errorf("CA_FILE: no certificate")
	}
	cert, err := tls.LoadX509KeyPair(os.Getenv("TLS_CERT_FILE"), os.Getenv("TLS_KEY_FILE"))
	if err != nil {
		return err
	}
	router, err := url.Parse(os.Getenv("ROUTER_URL"))
	if err != nil {
		return err
	}
	services := map[string]*url.URL{}
	for _, pair := range strings.Split(os.Getenv("SERVICE_URLS"), ",") {
		name, raw, ok := strings.Cut(strings.TrimSpace(pair), "=")
		u, err := url.Parse(raw)
		if !ok || err != nil {
			return fmt.Errorf("SERVICE_URLS: %q", pair)
		}
		services[name] = u
	}
	raw, err := os.ReadFile(os.Getenv("OWNERS_FILE"))
	if err != nil {
		return err
	}
	var owners map[string]map[string]string
	if err := yaml.Unmarshal(raw, &owners); err != nil {
		return err
	}

	toRouter := httputil.NewSingleHostReverseProxy(router)
	front := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		for k := range r.Header { // nothing a caller sends may look like the edge's own word
			// The phone's device proof is a credential the router checks (ADR-0020), not an identity header.
			if strings.EqualFold(k, "X-FacePal-App-Attestation") {
				continue
			}
			if strings.HasPrefix(strings.ToLower(k), "x-facepal-") || strings.EqualFold(k, "X-Forwarded-Client-Cert") {
				r.Header.Del(k)
			}
		}
		if r.TLS != nil && len(r.TLS.VerifiedChains) > 0 {
			leaf := r.TLS.VerifiedChains[0][0]
			sum := sha256.Sum256(leaf.Raw)
			r.Header.Set("X-Forwarded-Client-Cert", fmt.Sprintf(`Hash=%s;Subject="%s"`, hex.EncodeToString(sum[:]), leaf.Subject.String()))
		}
		r.Header.Set("X-FacePal-API", "payment-v1")
		toRouter.ServeHTTP(w, r)
	})
	cell := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		op := r.Header.Get("X-FacePal-Operation")
		svc := services[owners["payment-v1"][op]]
		if svc == nil {
			http.Error(w, "no service for "+op, http.StatusBadGateway)
			return
		}
		log.Info("routed", "operation", op, "tenant", r.Header.Get("X-FacePal-Tenant"))
		httputil.NewSingleHostReverseProxy(svc).ServeHTTP(w, r)
	})

	go func() {
		srv := &http.Server{Addr: os.Getenv("CELL_ADDR"), Handler: cell, ReadHeaderTimeout: 5 * time.Second}
		log.Error("cell stopped", "error", srv.ListenAndServe())
		os.Exit(1)
	}()
	srv := &http.Server{Addr: os.Getenv("FRONT_ADDR"), Handler: front, ReadHeaderTimeout: 5 * time.Second,
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, ClientCAs: cas, ClientAuth: tls.VerifyClientCertIfGiven,
			MinVersion: tls.VersionTLS12}}
	log.Info("edge listening", "front", srv.Addr, "cell", os.Getenv("CELL_ADDR"))
	return srv.ListenAndServeTLS("", "")
}
