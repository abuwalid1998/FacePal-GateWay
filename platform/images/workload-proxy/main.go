// Command workload-proxy gives a server FacePal does not write (the risk model's KServe container,
// the Feast feature server) the workload TLS every FacePal service has (ADR-0052, ADR-0054). It
// runs as the first container of the pod: it serves mutual TLS with the pod's SVID, answers only
// the callers contracts/callers.yaml names for the pod's own entry, and passes the request on,
// unchanged, to the server behind it on the pod's loopback. The server binds 127.0.0.1 only.
package main

import (
	"errors"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

func main() {
	log := logging.New(os.Stdout, "workload-proxy")
	if err := run(os.Getenv); err != nil {
		log.Error("workload-proxy stopped", "error", err)
		os.Exit(1)
	}
}

func env(getenv func(string) string, k, def string) string {
	if v := strings.TrimSpace(getenv(k)); v != "" {
		return v
	}
	return def
}

func run(getenv func(string) string) error {
	wl, err := workload.FromEnv(getenv)
	if err != nil {
		return err
	}
	if !wl.Enabled() {
		return errors.New("WORKLOAD_TLS_DIR is not set: the proxy exists to add workload TLS (ADR-0054)")
	}
	wl.Log = logging.New(os.Stdout, "workload-proxy")
	upstream, err := url.Parse(env(getenv, "UPSTREAM_URL", "http://127.0.0.1:8080"))
	if err != nil || upstream.Scheme != "http" || upstream.Host == "" {
		return errors.New("UPSTREAM_URL must be http://<loopback host>:<port>")
	}
	mgmt := &http.Server{
		Addr:              ":" + env(getenv, "MANAGEMENT_PORT", "8081"),
		Handler:           management(upstream, env(getenv, "UPSTREAM_READY_PATH", "/v2/health/ready")),
		ReadHeaderTimeout: 5 * time.Second,
	}
	go func() { _ = mgmt.ListenAndServe() }()
	srv := &http.Server{
		Addr:              env(getenv, "LISTEN_ADDR", ":8443"),
		Handler:           handler(wl, upstream),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
	}
	return wl.Serve(srv)
}

// handler checks the caller, then proxies to the server behind. Harden is outermost, as on
// every FacePal port. The servers behind speak GET and POST only, and their Server header,
// which names their runtime's version, stays inside the pod.
func handler(wl *workload.Workload, upstream *url.URL) http.Handler {
	proxy := &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(upstream)
			r.Out.Host = upstream.Host
		},
		ModifyResponse: func(r *http.Response) error {
			r.Header.Del("Server")
			return nil
		},
		ErrorHandler: func(w http.ResponseWriter, _ *http.Request, _ error) {
			httpkit.Problem(w, http.StatusBadGateway, "UPSTREAM_UNAVAILABLE", "the server behind the proxy did not answer")
		},
	}
	methods := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			w.Header().Set("Allow", "GET, POST")
			httpkit.Problem(w, http.StatusMethodNotAllowed, "METHOD_NOT_ALLOWED", "only GET and POST reach this server")
			return
		}
		proxy.ServeHTTP(w, r)
	})
	return httpkit.Harden(httpkit.DefaultMaxBody, nil)(wl.Authorize(methods))
}

// management is the plain port kubelet probes: live while the proxy runs, ready while the server
// behind answers its ready path.
func management(upstream *url.URL, readyPath string) http.Handler {
	client := &http.Client{Timeout: 2 * time.Second}
	ready := upstream.ResolveReference(&url.URL{Path: readyPath}).String()
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		req, _ := http.NewRequestWithContext(r.Context(), http.MethodGet, ready, nil)
		resp, err := client.Do(req)
		if err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	return mux
}
