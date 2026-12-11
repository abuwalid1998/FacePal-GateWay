// Command actor-keys copies the public halves of a bank's dashboard BFF signing key (Vault
// Transit key dashboard-bff-<tenant>, ecdsa-p256, not exportable) into the bank's tenant file as
// dashboard.actor_keys, which gateway-api trusts for X-FacePal-Actor and X-FacePal-Checker
// (ADR-0026, ADR-0031). Only public keys leave Vault; the change goes in by pull request, so a
// second person sees every key the gateway will trust.
//
//	VAULT_ADDR=... VAULT_TOKEN=... go run ./libs/go/actor/cmd/actor-keys -tenant sbka -write
//
// Without -write it prints the block. Run it again after each key rotation; keep old versions
// until no header signed with them can still arrive (60 seconds), then trim with Vault's
// min_available_version and run it again.
package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"gopkg.in/yaml.v3"
)

type key struct {
	Version int
	Kid     string
	PEM     string
}

func main() {
	tenant := flag.String("tenant", "", "the bank's tenant ID, e.g. sbka")
	file := flag.String("file", "", "the tenant file (default tenants/<tenant>.yaml)")
	name := flag.String("key", "", "the Transit key (default dashboard-bff-<tenant>)")
	doWrite := flag.Bool("write", false, "write the keys into the tenant file instead of printing them")
	flag.Parse()
	if *tenant == "" {
		fail(errors.New("-tenant is required"))
	}
	if *file == "" {
		*file = filepath.Join("tenants", *tenant+".yaml")
	}
	if *name == "" {
		*name = "dashboard-bff-" + *tenant
	}
	addr, token := os.Getenv("VAULT_ADDR"), os.Getenv("VAULT_TOKEN")
	if addr == "" || token == "" {
		fail(errors.New("VAULT_ADDR and VAULT_TOKEN are required"))
	}
	keys, err := fetch(&http.Client{Timeout: 10 * time.Second}, addr, token, *name)
	if err != nil {
		fail(err)
	}
	if !*doWrite {
		fmt.Print(block(keys))
		return
	}
	if err := write(*file, keys); err != nil {
		fail(err)
	}
	fmt.Fprintf(os.Stderr, "%s: %d key version(s) from %s\n", *file, len(keys), *name)
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "actor-keys:", err)
	os.Exit(1)
}

// fetch reads every available version's public key; each must be a P-256 PKIX public key.
func fetch(c *http.Client, addr, token, name string) ([]key, error) {
	req, err := http.NewRequest(http.MethodGet, strings.TrimRight(addr, "/")+"/v1/transit/keys/"+url.PathEscape(name), nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("X-Vault-Token", token)
	resp, err := c.Do(req)
	if err != nil {
		return nil, fmt.Errorf("vault: %w", err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("vault answered %d for transit key %s", resp.StatusCode, name)
	}
	var doc struct {
		Data struct {
			Type string `json:"type"`
			Keys map[string]struct {
				PublicKey string `json:"public_key"`
			} `json:"keys"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &doc); err != nil {
		return nil, fmt.Errorf("vault: %w", err)
	}
	if doc.Data.Type != "ecdsa-p256" {
		return nil, fmt.Errorf("transit key %s is %q, not ecdsa-p256", name, doc.Data.Type)
	}
	if len(doc.Data.Keys) == 0 {
		return nil, fmt.Errorf("transit key %s has no versions", name)
	}
	var out []key
	for v, k := range doc.Data.Keys {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			return nil, fmt.Errorf("transit key %s: version %q", name, v)
		}
		b, _ := pem.Decode([]byte(k.PublicKey))
		if b == nil || b.Type != "PUBLIC KEY" {
			return nil, fmt.Errorf("transit key %s v%d: not a PEM public key", name, n)
		}
		pub, err := x509.ParsePKIXPublicKey(b.Bytes)
		if err != nil {
			return nil, fmt.Errorf("transit key %s v%d: %w", name, n, err)
		}
		if ec, ok := pub.(*ecdsa.PublicKey); !ok || ec.Curve != elliptic.P256() {
			return nil, fmt.Errorf("transit key %s v%d: not a P-256 key", name, n)
		}
		out = append(out, key{n, fmt.Sprintf("%s-v%d", name, n), string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: b.Bytes}))})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Version < out[j].Version })
	return out, nil
}

// block is the dashboard.actor_keys entry as the tenant files write it.
func block(keys []key) string {
	if len(keys) == 0 {
		return "  actor_keys: []\n"
	}
	var b strings.Builder
	b.WriteString("  actor_keys:\n")
	for _, k := range keys {
		fmt.Fprintf(&b, "    - kid: %s\n      pem: |\n", k.Kid)
		for _, l := range strings.Split(strings.TrimRight(k.PEM, "\n"), "\n") {
			b.WriteString("        " + l + "\n")
		}
	}
	return b.String()
}

// write replaces only the actor_keys entry under the top-level dashboard key, keeping every
// other line and comment, and checks that the file then reads back with exactly these keys.
func write(file string, keys []key) error {
	orig, err := os.ReadFile(file)
	if err != nil {
		return err
	}
	lines := strings.SplitAfter(string(orig), "\n")
	start, end := -1, -1
	inDashboard := false
	for i, l := range lines {
		switch {
		case strings.HasPrefix(l, "dashboard:"):
			inDashboard = true
		case inDashboard && start < 0 && strings.HasPrefix(l, "  actor_keys:"):
			start = i
			end = i + 1
			for end < len(lines) && (strings.HasPrefix(lines[end], "    ") || strings.HasPrefix(lines[end], "  - ")) {
				end++
			}
		case len(l) > 0 && l[0] != ' ' && l[0] != '\n':
			inDashboard = false
		}
	}
	if start < 0 {
		return fmt.Errorf("%s: no dashboard.actor_keys entry", file)
	}
	updated := strings.Join(lines[:start], "") + block(keys) + strings.Join(lines[end:], "")

	var t tenants.Tenant
	if err := yaml.Unmarshal([]byte(updated), &t); err != nil {
		return fmt.Errorf("%s: %w", file, err)
	}
	want := make([]tenants.ActorKey, len(keys))
	for i, k := range keys {
		want[i] = tenants.ActorKey{Kid: k.Kid, PEM: k.PEM}
	}
	if !reflect.DeepEqual(t.Dashboard.ActorKeys, want) {
		return fmt.Errorf("%s: the keys do not read back as written", file)
	}
	if bytes.Equal([]byte(updated), orig) {
		return nil
	}
	info, err := os.Stat(file)
	if err != nil {
		return err
	}
	tmp := file + ".tmp"
	if err := os.WriteFile(tmp, []byte(updated), info.Mode().Perm()); err != nil {
		return err
	}
	return os.Rename(tmp, file)
}
