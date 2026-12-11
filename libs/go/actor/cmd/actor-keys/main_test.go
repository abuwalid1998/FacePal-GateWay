package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/abuwalid1998/facepal-gateway/libs/go/actor"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

func pemOf(t *testing.T, pub any) string {
	t.Helper()
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	return string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
}

// fakeVault answers GET /v1/transit/keys/<name> like Vault does, for the given token only.
func fakeVault(t *testing.T, name, keyType string, keys map[string]string) *httptest.Server {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("X-Vault-Token") != "test-token" {
			http.Error(w, `{"errors":["permission denied"]}`, http.StatusForbidden)
			return
		}
		if r.Method != http.MethodGet || r.URL.Path != "/v1/transit/keys/"+name {
			http.NotFound(w, r)
			return
		}
		versions := map[string]any{}
		for v, p := range keys {
			versions[v] = map[string]any{"name": "P-256", "public_key": p, "creation_time": "2026-12-01T09:00:00Z"}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"data": map[string]any{
			"name": name, "type": keyType, "exportable": false, "keys": versions,
		}})
	}))
	t.Cleanup(srv.Close)
	return srv
}

func copyTenants(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	files, _ := filepath.Glob("../../../../../tenants/*.yaml")
	if len(files) == 0 {
		t.Fatal("no tenant files")
	}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, filepath.Base(f)), b, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return dir
}

func TestWritesThePublicKeysIntoTheTenantFileAndNothingElse(t *testing.T) {
	k1, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	k2, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	srv := fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{"2": pemOf(t, &k2.PublicKey), "1": pemOf(t, &k1.PublicKey)})
	dir := copyTenants(t)
	file := filepath.Join(dir, "sbka.yaml")
	before, _ := os.ReadFile(file)

	keys, err := fetch(http.DefaultClient, srv.URL, "test-token", "dashboard-bff-sbka")
	if err != nil {
		t.Fatal(err)
	}
	if err := write(file, keys); err != nil {
		t.Fatal(err)
	}
	after, _ := os.ReadFile(file)

	// The gateway loads the file and knows both versions, under the kid the BFF signs with.
	ts, err := tenants.Load(dir)
	if err != nil {
		t.Fatal(err)
	}
	tk, err := actor.KeysFromTenants(ts)
	if err != nil {
		t.Fatal(err)
	}
	for kid, want := range map[string]*ecdsa.PublicKey{"dashboard-bff-sbka-v1": &k1.PublicKey, "dashboard-bff-sbka-v2": &k2.PublicKey} {
		got, ok := tk.Key("sbka", kid)
		if !ok || !got.Equal(want) {
			t.Fatalf("%s: not the Vault key", kid)
		}
	}
	if _, ok := tk.Key("sbkb", "dashboard-bff-sbka-v1"); ok {
		t.Fatal("another bank's file changed")
	}

	// Every other line of the file is as it was, comments included.
	strip := func(b []byte) string {
		var out []string
		skip := false
		for _, l := range strings.Split(string(b), "\n") {
			if strings.HasPrefix(l, "  actor_keys:") {
				skip = true
				continue
			}
			if skip && (strings.HasPrefix(l, "    ") || strings.HasPrefix(l, "  - ")) {
				continue
			}
			skip = false
			out = append(out, l)
		}
		return strings.Join(out, "\n")
	}
	if strip(before) != strip(after) {
		t.Fatalf("lines outside actor_keys changed:\n%s", after)
	}
	if !strings.Contains(string(after), "  actor_keys:\n    - kid: dashboard-bff-sbka-v1\n      pem: |\n        -----BEGIN PUBLIC KEY-----\n") {
		t.Fatalf("unexpected layout:\n%s", after)
	}

	// Running it again changes nothing.
	if err := write(file, keys); err != nil {
		t.Fatal(err)
	}
	again, _ := os.ReadFile(file)
	if string(again) != string(after) {
		t.Fatal("not idempotent")
	}
}

func TestRefusesAnythingButP256PublicKeys(t *testing.T) {
	rk, _ := rsa.GenerateKey(rand.Reader, 2048)
	ek, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	cases := map[string]*httptest.Server{
		"wrong type":    fakeVault(t, "dashboard-bff-sbka", "rsa-2048", map[string]string{"1": pemOf(t, &rk.PublicKey)}),
		"rsa in ec key": fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{"1": pemOf(t, &rk.PublicKey)}),
		"no versions":   fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{}),
		"bad version":   fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{"x": pemOf(t, &ek.PublicKey)}),
		"private key":   fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{"1": "-----BEGIN EC PRIVATE KEY-----\nAAAA\n-----END EC PRIVATE KEY-----\n"}),
	}
	for name, srv := range cases {
		if _, err := fetch(http.DefaultClient, srv.URL, "test-token", "dashboard-bff-sbka"); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	ok := fakeVault(t, "dashboard-bff-sbka", "ecdsa-p256", map[string]string{"1": pemOf(t, &ek.PublicKey)})
	if _, err := fetch(http.DefaultClient, ok.URL, "wrong-token", "dashboard-bff-sbka"); err == nil {
		t.Error("a refused token was not reported")
	}
}

func TestRefusesATenantFileWithoutADashboardBlock(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "x.yaml")
	_ = os.WriteFile(file, []byte("id: x\nname: X\n"), 0o600)
	if err := write(file, []key{{Version: 1, Kid: "dashboard-bff-x-v1", PEM: "-----BEGIN PUBLIC KEY-----\n-----END PUBLIC KEY-----\n"}}); err == nil {
		t.Fatal("accepted")
	}
}
