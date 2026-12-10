// Package softhsmtest gives Go tests a SoftHSM token, made at test time in a temporary
// directory (no PIN or key is committed). Skipped when SoftHSM is not installed, unless
// FACEPAL_REQUIRE_SOFTHSM=1. Call Stop from TestMain.
package softhsmtest

import (
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"sync"
	"testing"
)

// Token is one initialised SoftHSM token.
type Token struct {
	Library string
	Slot    uint
	Label   string
	PinFile string
	Pin     string
}

var (
	once  sync.Once
	tok   *Token
	dir   string
	setup error
)

// Library finds libsofthsm2.so, or "" when SoftHSM is not installed.
func Library() string {
	if l := os.Getenv("SOFTHSM_LIB"); l != "" {
		return l
	}
	for _, p := range []string{"/usr/lib/softhsm/libsofthsm2.so", "/usr/lib/x86_64-linux-gnu/softhsm/libsofthsm2.so",
		"/usr/lib/aarch64-linux-gnu/softhsm/libsofthsm2.so", "/usr/local/lib/softhsm/libsofthsm2.so", "/opt/homebrew/lib/softhsm/libsofthsm2.so"} {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	return ""
}

// Get returns the process's token, creating it on first use. SOFTHSM2_CONF is set for the
// process, so call Get before anything loads the library.
func Get(t testing.TB) *Token {
	t.Helper()
	once.Do(func() { tok, setup = create() })
	if setup != nil {
		if os.Getenv("FACEPAL_REQUIRE_SOFTHSM") == "1" {
			t.Fatalf("SoftHSM: %v", setup)
		}
		t.Skipf("SoftHSM: %v", setup)
	}
	return tok
}

var slotLine = regexp.MustCompile(`reassigned to slot (\d+)`)

func create() (*Token, error) {
	lib := Library()
	util, err := exec.LookPath("softhsm2-util")
	if lib == "" || err != nil {
		return nil, fmt.Errorf("not installed (apt install softhsm2)")
	}
	dir, err = os.MkdirTemp("", "softhsmtest-")
	if err != nil {
		return nil, err
	}
	tokens := filepath.Join(dir, "tokens")
	if err := os.Mkdir(tokens, 0o700); err != nil {
		return nil, err
	}
	conf := filepath.Join(dir, "softhsm2.conf")
	if err := os.WriteFile(conf, []byte("directories.tokendir = "+tokens+"\nobjectstore.backend = file\nlog.level = ERROR\n"), 0o600); err != nil {
		return nil, err
	}
	if err := os.Setenv("SOFTHSM2_CONF", conf); err != nil {
		return nil, err
	}
	pin, so := random(), random()
	out, err := exec.Command(util, "--init-token", "--free", "--label", "facepal-test", "--pin", pin, "--so-pin", so).CombinedOutput()
	if err != nil {
		return nil, fmt.Errorf("init token: %v: %s", err, out)
	}
	m := slotLine.FindSubmatch(out)
	if m == nil {
		return nil, fmt.Errorf("no slot in %q", out)
	}
	slot, _ := strconv.ParseUint(string(m[1]), 10, 32)
	pinFile := filepath.Join(dir, "pin")
	if err := os.WriteFile(pinFile, []byte(pin), 0o600); err != nil {
		return nil, err
	}
	return &Token{Library: lib, Slot: uint(slot), Label: "facepal-test", PinFile: pinFile, Pin: pin}, nil
}

func random() string {
	b := make([]byte, 12)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// Stop removes the token directory.
func Stop() {
	if dir != "" {
		_ = os.RemoveAll(dir)
	}
}
