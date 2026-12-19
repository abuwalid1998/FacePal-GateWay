package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/internal/install"
	"github.com/abuwalid1998/facepal-gateway/libs/go/softhsmtest"
)

func TestMain(m *testing.M) {
	code := m.Run()
	softhsmtest.Stop()
	os.Exit(code)
}

type ca struct {
	key  *ecdsa.PrivateKey
	cert *x509.Certificate
	pem  []byte
}

func newCA(t *testing.T) *ca {
	t.Helper()
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	tpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "FacePal test connector CA"},
		NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour), IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageCertSign}
	der, err := x509.CreateCertificate(rand.Reader, tpl, tpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	cert, _ := x509.ParseCertificate(der)
	return &ca{key, cert, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})}
}

// sign issues a certificate for a public key, as FacePal does for a bank's request.
func (c *ca) sign(t *testing.T, csr *x509.CertificateRequest, pub any) []byte {
	t.Helper()
	tpl := &x509.Certificate{SerialNumber: big.NewInt(time.Now().UnixNano()), Subject: csr.Subject, DNSNames: csr.DNSNames,
		IPAddresses: csr.IPAddresses, NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth}}
	der, err := x509.CreateCertificate(rand.Reader, tpl, c.cert, pub, c.key)
	if err != nil {
		t.Fatal(err)
	}
	return pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
}

func (c *ca) client(t *testing.T, cn string) tls.Certificate {
	t.Helper()
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	certPEM := c.sign(t, &x509.CertificateRequest{Subject: pkix.Name{CommonName: cn}}, &key.PublicKey)
	der, _ := x509.MarshalECPrivateKey(key)
	pair, err := tls.X509KeyPair(certPEM, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: der}))
	if err != nil {
		t.Fatal(err)
	}
	return pair
}

func freeAddr(t *testing.T) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = l.Close() }()
	return l.Addr().String()
}

func command(t *testing.T, bin string, args ...string) (string, string) {
	t.Helper()
	var out, errb bytes.Buffer
	cmd := exec.Command(bin, args...)
	cmd.Stdout, cmd.Stderr = &out, &errb
	if err := cmd.Run(); err != nil {
		t.Fatalf("%v: %v\n%s", args, err, errb.String())
	}
	return out.String(), errb.String()
}

// The bank's whole path on a clean server: install, make the key in the HSM, get the request
// signed, run; FacePal's engine (and only it) reaches the instruction port over mutual TLS.
func TestInstallKeygenAndRunOnACleanServer(t *testing.T) {
	tok := softhsmtest.Get(t) // sets SOFTHSM2_CONF, which the binary inherits
	dir := t.TempDir()
	bin := filepath.Join(dir, "facepal-connector")
	if out, err := exec.Command("go", "build", "-ldflags", "-X main.version=9.9.9", "-o", bin, ".").CombinedOutput(); err != nil {
		t.Fatalf("build: %v\n%s", err, out)
	}
	if out, _ := command(t, bin, "version"); strings.TrimSpace(out) != "facepal-connector 9.9.9" {
		t.Fatalf("version: %q", out)
	}
	prefix := filepath.Join(dir, "root")
	ins, local, mgmt := freeAddr(t), freeAddr(t), freeAddr(t)
	out, _ := command(t, bin, "install", "--prefix", prefix, "--bank-id", "sbka", "--mode", "sandbox",
		"--hsm-library", tok.Library, "--hsm-slot", fmt.Sprint(tok.Slot), "--key-label", "connector-cmd-test",
		"--orchestrator-url", "http://127.0.0.1:1", "--jwks-url", "http://127.0.0.1:1/.well-known/jwks.json",
		"--listen-instructions", ins, "--listen-local", local, "--listen-management", mgmt,
		"--facepal-client", "transaction-engine.facepal.internal")
	p := install.PathsFor(prefix)
	if !strings.Contains(out, "keygen --config "+p.Config) {
		t.Fatalf("install output: %s", out)
	}
	pin, _ := os.ReadFile(tok.PinFile)
	if err := os.WriteFile(p.PinFile, pin, 0o400); err != nil {
		t.Fatal(err)
	}

	csrPEM, _ := command(t, bin, "keygen", "--config", p.Config, "--ip", "127.0.0.1")
	block, _ := pem.Decode([]byte(csrPEM))
	if block == nil || block.Type != "CERTIFICATE REQUEST" {
		t.Fatalf("keygen printed %q", csrPEM)
	}
	csr, err := x509.ParseCertificateRequest(block.Bytes)
	if err != nil || csr.CheckSignature() != nil || csr.Subject.CommonName != "connector.sbka.sandbox.facepal.test" {
		t.Fatalf("request: %v %+v", err, csr)
	}
	if _, stderr := command(t, bin, "keygen", "--config", p.Config); !strings.Contains(stderr, "existing key") {
		t.Fatalf("a second keygen must reuse the key: %s", stderr)
	}
	facepal := newCA(t)
	if err := os.WriteFile(p.Cert, facepal.sign(t, csr, csr.PublicKey), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p.FacePalCA, facepal.pem, 0o644); err != nil {
		t.Fatal(err)
	}

	var logs bytes.Buffer
	run := exec.Command(bin, "run", "--config", p.Config)
	run.Stdout, run.Stderr = &logs, &logs
	if err := run.Start(); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- run.Wait() }()
	defer func() {
		if run.ProcessState == nil {
			_ = run.Process.Kill()
		}
	}()
	ready := false
	for i := 0; i < 100 && !ready; i++ {
		if r, err := http.Get("http://" + mgmt + "/readyz"); err == nil {
			ready = r.StatusCode == http.StatusOK
			_ = r.Body.Close()
		}
		if !ready {
			time.Sleep(50 * time.Millisecond)
		}
	}
	if !ready {
		t.Fatalf("not ready:\n%s", logs.String())
	}

	roots := x509.NewCertPool()
	roots.AddCert(facepal.cert)
	post := func(cert *tls.Certificate) (*http.Response, error) {
		cfg := &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}
		if cert != nil {
			cfg.Certificates = []tls.Certificate{*cert}
		}
		c := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: cfg}}
		return c.Post("https://"+ins+"/v1/instructions", "application/jwt", strings.NewReader("not.a.jwt"))
	}
	engine := facepal.client(t, "transaction-engine.facepal.internal")
	resp, err := post(&engine)
	if err != nil {
		t.Fatalf("the engine cannot reach the connector: %v\n%s", err, logs.String())
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("a malformed instruction: %d", resp.StatusCode)
	}
	other := facepal.client(t, "merchant-api.facepal.internal")
	if resp, err := post(&other); err != nil || resp.StatusCode != http.StatusForbidden {
		t.Fatalf("another FacePal service: %v %v", resp, err)
	}
	if _, err := post(nil); err == nil {
		t.Fatal("a caller without a certificate got through")
	}

	_ = run.Process.Signal(syscall.SIGTERM)
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("exit: %v\n%s", err, logs.String())
		}
	case <-time.After(15 * time.Second):
		t.Fatal("no clean shutdown")
	}
	for _, secret := range []string{strings.TrimSpace(string(pin)), "not.a.jwt"} {
		if strings.Contains(logs.String(), secret) {
			t.Fatalf("logs contain %q", secret)
		}
	}
}

// ASVS 9.1.3 (stage W finding W4-03): the connector's TLS 1.2 suites all have forward secrecy and
// AEAD; none is CBC, SHA-1 or on Go's insecure list.
func TestASVS9_1_3TheConnectorOffersOnlyAEADSuites(t *testing.T) {
	insecure := map[uint16]bool{}
	for _, c := range tls.InsecureCipherSuites() {
		insecure[c.ID] = true
	}
	if len(aeadSuites) == 0 {
		t.Fatal("no suites: Go's defaults would include CBC")
	}
	for _, id := range aeadSuites {
		name := tls.CipherSuiteName(id)
		if insecure[id] || !strings.HasPrefix(name, "TLS_ECDHE_") || strings.Contains(name, "CBC") || strings.HasSuffix(name, "_SHA") {
			t.Errorf("%s is not an ECDHE AEAD suite", name)
		}
	}
}
