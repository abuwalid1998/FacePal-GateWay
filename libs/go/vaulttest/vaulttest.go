// Package vaulttest starts a real Vault for Go tests (`vault server -dev`, in memory, random
// port, a root token generated now and written to a 0600 file), as the Kotlin LocalVault
// fixture does. The binary comes from VAULT_BIN or PATH. Skipped when missing, unless
// FACEPAL_REQUIRE_VAULT=1 (CI).
package vaulttest

import (
	"bytes"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// Server is a running dev Vault.
type Server struct {
	Address   string
	TokenFile string
	token     string
	err       error
}

var (
	once sync.Once
	srv  Server
	cmd  *exec.Cmd
	dir  string
)

// TransitKey starts Vault if needed and makes sure the derived Transit key name exists, as
// platform/security/vault/configure.sh creates it.
func TransitKey(t testing.TB, name string) *Server {
	t.Helper()
	once.Do(start)
	if srv.err != nil {
		if os.Getenv("FACEPAL_REQUIRE_VAULT") == "1" {
			t.Fatalf("Vault: %v", srv.err)
		}
		t.Skipf("Vault: %v", srv.err)
	}
	if code := srv.post("/v1/transit/keys/"+name, `{"derived":true,"exportable":false}`); code/100 != 2 {
		t.Fatalf("creating transit key %s: %d", name, code)
	}
	return &srv
}

func (s *Server) post(path, body string) int {
	req, _ := http.NewRequest("POST", s.Address+path, bytes.NewBufferString(body))
	req.Header.Set("X-Vault-Token", s.token)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return 0
	}
	_ = resp.Body.Close()
	return resp.StatusCode
}

func binary() string {
	if b := os.Getenv("VAULT_BIN"); b != "" {
		return b
	}
	if b, err := exec.LookPath("vault"); err == nil {
		return b
	}
	return ""
}

func start() {
	bin := binary()
	if bin == "" {
		srv.err = fmt.Errorf("vault binary not installed (set VAULT_BIN)")
		return
	}
	var err error
	if dir, err = os.MkdirTemp("", "facepal-vault"); err != nil {
		srv.err = err
		return
	}
	b := make([]byte, 24)
	_, _ = rand.Read(b)
	srv.token = hex.EncodeToString(b)
	srv.TokenFile = filepath.Join(dir, "token")
	if err := os.WriteFile(srv.TokenFile, []byte(srv.token), 0o600); err != nil {
		srv.err = err
		return
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		srv.err = err
		return
	}
	addr := l.Addr().String()
	_ = l.Close()
	log, _ := os.Create(filepath.Join(dir, "log"))
	cmd = exec.Command(bin, "server", "-dev", "-dev-root-token-id="+srv.token, "-dev-listen-address="+addr)
	cmd.Env = append(os.Environ(), "HOME="+dir, "VAULT_TOKEN=")
	cmd.Stdout, cmd.Stderr = log, log
	if err := cmd.Start(); err != nil {
		srv.err = err
		return
	}
	srv.Address = "http://" + addr
	for i := 0; i < 100; i++ {
		if c := srv.post("/v1/sys/mounts/transit", `{"type":"transit"}`); c/100 == 2 {
			return
		}
		time.Sleep(100 * time.Millisecond)
	}
	out, _ := os.ReadFile(filepath.Join(dir, "log"))
	srv.err = fmt.Errorf("dev server did not start: %s", out)
}

// Stop stops the server. Call it from TestMain after m.Run.
func Stop() {
	if cmd != nil && cmd.Process != nil {
		_ = cmd.Process.Kill()
		_, _ = cmd.Process.Wait()
	}
	if dir != "" {
		_ = os.RemoveAll(dir)
	}
}
