package tenants

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadsTheRepositoryTenants(t *testing.T) {
	ts, err := Load("../../../tenants")
	if err != nil {
		t.Fatal(err)
	}
	if len(ts) < 2 {
		t.Fatalf("got %d tenants", len(ts))
	}
	for _, x := range ts {
		if x.RateLimits.PerSecond <= 0 || x.RateLimits.Burst <= 0 {
			t.Fatalf("%s has no rate limit", x.ID)
		}
	}
}

func TestRefusesAClientClaimedByTwoTenants(t *testing.T) {
	dir := t.TempDir()
	write := func(name, body string) {
		if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	write("a.yaml", "id: a\ncell: cell-01\nclients: {oauth_client_ids: [shared]}\n")
	write("b.yaml", "id: b\ncell: cell-01\nclients: {oauth_client_ids: [shared]}\n")
	if _, err := Load(dir); err == nil || !strings.Contains(err.Error(), "shared") {
		t.Fatalf("want a duplicate client error, got %v", err)
	}
}

func TestRefusesATenantWithoutACell(t *testing.T) {
	dir := t.TempDir()
	_ = os.WriteFile(filepath.Join(dir, "a.yaml"), []byte("id: a\n"), 0o600)
	if _, err := Load(dir); err == nil {
		t.Fatal("accepted")
	}
}
