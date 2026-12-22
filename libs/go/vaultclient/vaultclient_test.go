package vaultclient

import (
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func Test_B1_vault_is_trusted_through_its_own_CA_only(t *testing.T) {
	srv := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	defer srv.Close()
	ca := filepath.Join(t.TempDir(), "ca.crt")
	raw := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: srv.Certificate().Raw})
	if err := os.WriteFile(ca, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	trusted, err := New(ca)
	if err != nil {
		t.Fatal(err)
	}
	resp, err := trusted.Get(srv.URL)
	if err != nil {
		t.Fatal(err)
	}
	_ = resp.Body.Close()
	plain, _ := New("")
	if _, err := plain.Get(srv.URL); err == nil {
		t.Fatal("a certificate from an unknown CA was accepted")
	}
	empty := filepath.Join(t.TempDir(), "empty.crt")
	_ = os.WriteFile(empty, nil, 0o600)
	for _, f := range []string{"/no/such/ca.crt", empty} {
		if _, err := New(f); err == nil {
			t.Fatalf("%s was accepted", f)
		}
	}
}
