package main

import (
	"fmt"
	"net/http"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
)

// schemePaths are the only paths a card scheme calls; they carry the scheme's own signature
// (schemeauth), not an SVID (ADR-0052).
var schemePaths = map[string]bool{
	"/v1/schemes/visa/notifications":       true,
	"/v1/schemes/mastercard/notifications": true,
}

// schemeOnly serves the scheme notification paths and nothing else, for SCHEME_PORT.
func schemeOnly(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !schemePaths[r.URL.Path] {
			httpkit.Problem(w, http.StatusNotFound, "NOT_FOUND", "only scheme notifications are served here")
			return
		}
		h.ServeHTTP(w, r)
	})
}

// engineFor says which engine answers each card results URL: the bank's cell's. A URL shared by
// banks of two cells is refused, since the token service could not tell which engine to expect.
func engineFor(w *workload.Workload, urls, cells map[string]string) (map[string]workload.ID, error) {
	out := map[string]workload.ID{}
	for tenant, u := range urls {
		id, err := w.IDIn("transaction-engine", cells[tenant])
		if err != nil {
			return nil, fmt.Errorf("card results for %s: %w", tenant, err)
		}
		if prev, ok := out[u]; ok && prev != id {
			return nil, fmt.Errorf("CARD_RESULTS_URL %s serves %s and %s: put {cell} in it", u, prev.Namespace, id.Namespace)
		}
		out[u] = id
	}
	return out, nil
}

// resultsTransport presents the token service's SVID and expects the engine of the URL's cell.
func resultsTransport(w *workload.Workload, engines map[string]workload.ID) http.RoundTripper {
	return w.TransportTo(func(r *http.Request) (workload.ID, error) {
		id, ok := engines[r.URL.Scheme+"://"+r.URL.Host+r.URL.Path]
		if !ok {
			return workload.ID{}, fmt.Errorf("no engine is known for %s", r.URL.Host)
		}
		return id, nil
	})
}
