// Package pgtest starts a real PostgreSQL for Go tests from the binaries on the machine, as the
// Kotlin LocalPostgres fixture does: no Docker, trust authentication on 127.0.0.1 and a random
// port, one server per test binary, a fresh database per caller. Without binaries the test is
// skipped, unless FACEPAL_REQUIRE_POSTGRES=1 (CI), which makes it fail.
package pgtest

import (
	"database/sql"
	"fmt"
	"net"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"regexp"
	"sync"
	"testing"

	_ "github.com/jackc/pgx/v5/stdlib" // database/sql driver for the admin connection
)

type server struct {
	port int
	err  error
}

var (
	once sync.Once
	srv  server
	mu   sync.Mutex
	name = regexp.MustCompile(`^[a-z][a-z0-9_]{0,40}$`)
)

// URL creates database db (dropping an old one) and returns its connection URL.
func URL(t testing.TB, db string) string {
	t.Helper()
	once.Do(start)
	if srv.err != nil {
		if os.Getenv("FACEPAL_REQUIRE_POSTGRES") == "1" {
			t.Fatalf("PostgreSQL: %v", srv.err)
		}
		t.Skipf("PostgreSQL: %v", srv.err)
	}
	if !name.MatchString(db) {
		t.Fatalf("database name %q", db)
	}
	mu.Lock()
	defer mu.Unlock()
	admin, err := sql.Open("pgx", fmt.Sprintf("postgres://facepal@127.0.0.1:%d/postgres", srv.port))
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = admin.Close() }()
	for _, q := range []string{"DROP DATABASE IF EXISTS " + db + " WITH (FORCE)", "CREATE DATABASE " + db} {
		if _, err := admin.Exec(q); err != nil {
			t.Fatal(err)
		}
	}
	return fmt.Sprintf("postgres://facepal@127.0.0.1:%d/%s", srv.port, db)
}

func binDir() string {
	if d := os.Getenv("PG_BIN"); d != "" {
		return d
	}
	dirs, _ := filepath.Glob("/usr/lib/postgresql/*/bin")
	dirs = append(dirs, "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
	for _, d := range dirs {
		if _, err := os.Stat(filepath.Join(d, "pg_ctl")); err == nil {
			return d
		}
	}
	return ""
}

func start() {
	bin := binDir()
	if bin == "" {
		srv.err = fmt.Errorf("binaries not found (install postgresql or set PG_BIN)")
		return
	}
	dir, err := os.MkdirTemp("", "facepal-pg")
	if err != nil {
		srv.err = err
		return
	}
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		srv.err = err
		return
	}
	port := l.Addr().(*net.TCPAddr).Port
	_ = l.Close()
	// PostgreSQL refuses to run as root; in root containers run it as nobody.
	var as []string
	if u, _ := user.Current(); u != nil && u.Uid == "0" {
		as = []string{"runuser", "-u", "nobody", "--"}
		_ = os.Chmod(dir, 0o777)
	}
	data := filepath.Join(dir, "data")
	run := func(args ...string) error {
		cmd := append(append([]string{}, as...), args...)
		out, err := exec.Command(cmd[0], cmd[1:]...).CombinedOutput()
		if err != nil {
			return fmt.Errorf("%s: %v: %s", args[0], err, out)
		}
		return nil
	}
	if err := run(filepath.Join(bin, "initdb"), "-D", data, "-U", "facepal", "--auth=trust", "-E", "UTF8", "--no-sync"); err != nil {
		srv.err = err
		return
	}
	opts := fmt.Sprintf("-p %d -k %s -c listen_addresses=127.0.0.1 -c fsync=off -c max_connections=200", port, dir)
	if err := run(filepath.Join(bin, "pg_ctl"), "-D", data, "-w", "-l", filepath.Join(dir, "log"), "start", "-o", opts); err != nil {
		srv.err = err
		return
	}
	srv.port = port
	stopAtExit(func() {
		_ = run(filepath.Join(bin, "pg_ctl"), "-D", data, "-m", "immediate", "stop")
		_ = os.RemoveAll(dir)
	})
}
