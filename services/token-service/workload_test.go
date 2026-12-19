package main

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

// ADR-0052: with workload TLS the card schemes, which have no SVID, reach only their two
// notification paths, on a port of their own.
func TestASVS1_2_2TheSchemePortServesSchemeNotificationsOnly(t *testing.T) {
	var reached []string
	h := schemeOnly(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) { reached = append(reached, r.URL.Path) }))
	for path, want := range map[string]int{
		"/v1/schemes/visa/notifications":       200,
		"/v1/schemes/mastercard/notifications": 200,
		"/internal/v1/cards":                   404,
		"/v1/schemes/../internal/v1/cards":     404,
	} {
		w := httptest.NewRecorder()
		h.ServeHTTP(w, httptest.NewRequest(http.MethodPost, path, nil))
		if w.Code != want {
			t.Errorf("%s: %d, want %d", path, w.Code, want)
		}
	}
	if len(reached) != 2 {
		t.Fatalf("reached %v", reached)
	}
}

// From pci the token service names the cell of the engine it reports to.
func TestASVS1_9_2CardResultsExpectTheEngineOfTheBanksCell(t *testing.T) {
	ca, err := workloadtest.NewCA("facepal.local")
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	s, _ := ca.Issue("spiffe://facepal.local/ns/pci/sa/token-service")
	if err := ca.Write(dir, s); err != nil {
		t.Fatal(err)
	}
	callers, _ := workload.LoadCallers()
	w, err := workload.New(dir, callers, nil)
	if err != nil {
		t.Fatal(err)
	}
	urls := map[string]string{"sbka": "https://transaction-engine.cell-01:8080/internal/v1/card-results",
		"sbkc": "https://transaction-engine.cell-02:8080/internal/v1/card-results"}
	cells := map[string]string{"sbka": "cell-01", "sbkc": "cell-02"}
	got, err := engineFor(w, urls, cells)
	if err != nil {
		t.Fatal(err)
	}
	if id, ok := got["https://transaction-engine.cell-02:8080/internal/v1/card-results"]; !ok || id.Namespace != "cell-02" ||
		id.ServiceAccount != "transaction-engine" {
		t.Fatalf("expected %v", got)
	}
	// One URL for two cells cannot say which engine answers.
	urls["sbkc"] = urls["sbka"]
	if _, err := engineFor(w, urls, cells); err == nil {
		t.Fatal("one results URL for two cells was accepted")
	}
}
