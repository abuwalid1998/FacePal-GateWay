// Command edge stands in for the edge in the end-to-end run (make e2e): Envoy Gateway's mTLS
// listener in front of the real cell router, and the cell's service routing behind it. Local
// only; production uses platform/edge.
//
//	front    TLS on FRONT_ADDR; verifies client certificates against CA_FILE and passes the subject
//	         to the cell router as Envoy does (X-Forwarded-Client-Cert), with X-FacePal-API: payment-v1.
//	         With ENVOY_SVID_DIR it reaches the router (ROUTER_URL https) over mutual TLS as the
//	         edge's Envoy and accepts only ROUTER_ID, as Envoy does with its SVID from SPIRE (ADR-0053).
//	gateway  TLS on GATEWAY_ADDR (optional): the gateway-v1 host, X-FacePal-API: gateway-v1. The
//	         bearer token goes on to the cell router, which verifies it (OAUTH_JWKS_URL).
//	cell     an HTTP CONNECT proxy on CELL_ADDR that plays the cell's service names: the cell router
//	         (SERVICE_HOST "{service}.{cell}:8080") and gateway-api ("{service}:8080") reach the
//	         services through it as HTTPS_PROXY, SERVICE_URLS "transaction-engine=https://127.0.0.1:8098,...".
//	         It only joins the bytes: workload TLS runs end to end between the two services, which
//	         check each other's SPIFFE IDs (ADR-0052), as a cluster's DNS would leave them to.
package main

import (
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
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
	toRouter := httputil.NewSingleHostReverseProxy(router)
	if toRouter.Transport, err = routerTransport(os.Getenv("ENVOY_SVID_DIR"), os.Getenv("ROUTER_ID")); err != nil {
		return err
	}
	toRouter.ModifyResponse = func(resp *http.Response) error {
		log.Info("routed", "method", resp.Request.Method, "path", resp.Request.URL.Path, "status", resp.StatusCode)
		return nil
	}
	front := func(api string) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			edge(r, api)
			toRouter.ServeHTTP(w, r)
		}
	}
	cell := cellSide(services, log)

	go func() {
		srv := &http.Server{Addr: os.Getenv("CELL_ADDR"), Handler: cell, ReadHeaderTimeout: 5 * time.Second}
		log.Error("cell stopped", "error", srv.ListenAndServe())
		os.Exit(1)
	}()
	tlsConfig := &tls.Config{Certificates: []tls.Certificate{cert}, ClientCAs: cas, ClientAuth: tls.VerifyClientCertIfGiven,
		MinVersion: tls.VersionTLS12}
	if addr := os.Getenv("GATEWAY_ADDR"); addr != "" {
		go func() {
			srv := &http.Server{Addr: addr, Handler: front("gateway-v1"), ReadHeaderTimeout: 5 * time.Second,
				TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, MinVersion: tls.VersionTLS12}}
			log.Error("gateway stopped", "error", srv.ListenAndServeTLS("", ""))
			os.Exit(1)
		}()
	}
	srv := &http.Server{Addr: os.Getenv("FRONT_ADDR"), Handler: front("payment-v1"), ReadHeaderTimeout: 5 * time.Second,
		TLSConfig: tlsConfig}
	log.Info("edge listening", "front", srv.Addr, "gateway", os.Getenv("GATEWAY_ADDR"), "cell", os.Getenv("CELL_ADDR"))
	return srv.ListenAndServeTLS("", "")
}

// routerTransport is plain HTTP without an SVID, otherwise mutual TLS as the edge's Envoy to the
// router's SPIFFE ID only.
func routerTransport(dir, routerID string) (http.RoundTripper, error) {
	if dir == "" {
		return http.DefaultTransport, nil
	}
	id, ok := workload.ParseID(routerID)
	if !ok {
		return nil, fmt.Errorf("ROUTER_ID: %q is not a SPIFFE ID", routerID)
	}
	w, err := workload.New(dir, nil, nil)
	if err != nil {
		return nil, err
	}
	return w.TransportTo(func(*http.Request) (workload.ID, error) { return id, nil }), nil
}

var credentialHeaders = map[string]bool{"X-Facepal-App-Attestation": true, "X-Facepal-Actor": true, "X-Facepal-Checker": true}

// edge does what Envoy does before the cell router: drops anything that looks like its own
// headers, passes a verified client certificate's subject and names the API.
func edge(r *http.Request, api string) {
	for k := range r.Header { // nothing a caller sends may look like the edge's own word
		// Credentials checked further in, not the edge's own word, pass as at the real edge: the
		// phone's device proof (the router, ADR-0020) and the dashboard's signed acting user and
		// checker (gateway-api, ADR-0026).
		if credentialHeaders[http.CanonicalHeaderKey(k)] {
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
	r.Header.Set("X-FacePal-API", api)
}

// cellSide plays the cell's service names: it tunnels a CONNECT to "{service}:8080" or
// "{service}.{cell}:8080" to that service's address and refuses everything else.
func cellSide(services map[string]*url.URL, log *slog.Logger) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect {
			http.Error(w, "the cell side only tunnels (CONNECT)", http.StatusMethodNotAllowed)
			return
		}
		name, _, _ := strings.Cut(r.URL.Hostname(), ".") // "{service}" or "{service}.{cell}"
		svc := services[name]
		if svc == nil {
			http.Error(w, "no service "+name, http.StatusBadGateway)
			return
		}
		log.Info("in cell", "service", name)
		tunnel(w, svc.Host)
	})
}

// tunnel joins the client to addr once the CONNECT is answered.
func tunnel(w http.ResponseWriter, addr string) {
	up, err := net.DialTimeout("tcp", addr, 5*time.Second)
	if err != nil {
		http.Error(w, "service unreachable", http.StatusBadGateway)
		return
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		_ = up.Close()
		http.Error(w, "no hijacking", http.StatusInternalServerError)
		return
	}
	down, buf, err := hj.Hijack()
	if err != nil {
		_ = up.Close()
		return
	}
	_, _ = io.WriteString(down, "HTTP/1.1 200 Connection established\r\n\r\n")
	go func() {
		_, _ = io.Copy(up, buf) // what the client sent after the CONNECT is in buf first
		_ = up.(*net.TCPConn).CloseWrite()
	}()
	_, _ = io.Copy(down, up)
	_ = down.Close()
	_ = up.Close()
}
