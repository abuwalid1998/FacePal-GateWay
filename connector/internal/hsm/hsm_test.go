package hsm

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/miekg/pkcs11"

	"github.com/abuwalid1998/facepal-gateway/libs/go/softhsmtest"
)

func TestMain(m *testing.M) {
	code := m.Run()
	softhsmtest.Stop()
	os.Exit(code)
}

func config(t *testing.T, label string) Config {
	tok := softhsmtest.Get(t)
	slot := tok.Slot
	return Config{Library: tok.Library, Slot: &slot, PinFile: tok.PinFile, KeyLabel: label}
}

// The key is made in the HSM, cannot be read out, and signs a real mutual TLS handshake.
func TestTheKeyStaysInTheHSMAndSignsMutualTLS(t *testing.T) {
	c := config(t, "connector-tls")
	if _, err := Open(c); !errors.Is(err, ErrNoKey) {
		t.Fatalf("before keygen: %v", err)
	}
	k, created, err := Generate(c)
	if err != nil || !created {
		t.Fatalf("generate: %v %v", created, err)
	}
	if k2, created, err := Generate(c); err != nil || created || !k2.Signer.Public().(*ecdsa.PublicKey).Equal(k.Signer.Public()) {
		t.Fatalf("a second keygen must keep the key: %v %v", created, err)
	} else {
		_ = k2.Close()
	}

	// A test CA signs the CSR, as FacePal's connector CA would.
	caKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	caTmpl := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test connector CA"},
		NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour), IsCA: true, BasicConstraintsValid: true,
		KeyUsage: x509.KeyUsageCertSign}
	caDER, _ := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	ca, _ := x509.ParseCertificate(caDER)
	csrPEM, err := k.CSR(pkix.Name{CommonName: "connector.sbka.sandbox.facepal.test"}, nil, []net.IP{net.ParseIP("127.0.0.1")})
	if err != nil {
		t.Fatal(err)
	}
	b, _ := pem.Decode(csrPEM)
	csr, err := x509.ParseCertificateRequest(b.Bytes)
	if err != nil || csr.CheckSignature() != nil {
		t.Fatalf("CSR: %v", err)
	}
	leafDER, _ := x509.CreateCertificate(rand.Reader, &x509.Certificate{SerialNumber: big.NewInt(2), Subject: csr.Subject,
		IPAddresses: csr.IPAddresses, NotBefore: time.Now().Add(-time.Minute), NotAfter: time.Now().Add(time.Hour),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageClientAuth, x509.ExtKeyUsageServerAuth}},
		ca, csr.PublicKey, caKey)
	certFile := filepath.Join(t.TempDir(), "connector.crt")
	_ = os.WriteFile(certFile, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: leafDER}), 0o644)
	cert, err := k.Certificate(certFile)
	if err != nil {
		t.Fatal(err)
	}

	pool := x509.NewCertPool()
	pool.AddCert(ca)
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, r.TLS.PeerCertificates[0].Subject.CommonName)
	}))
	srv.TLS = &tls.Config{ClientAuth: tls.RequireAndVerifyClientCert, ClientCAs: pool, MinVersion: tls.VersionTLS12}
	srv.StartTLS()
	defer srv.Close()
	srvPool := x509.NewCertPool()
	srvPool.AddCert(srv.Certificate())
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{
		Certificates: []tls.Certificate{cert}, RootCAs: srvPool, MinVersion: tls.VersionTLS12}}}
	resp, err := client.Get(srv.URL)
	if err != nil {
		t.Fatalf("mutual TLS with the HSM key: %v", err)
	}
	body, _ := io.ReadAll(resp.Body)
	_ = resp.Body.Close()
	if string(body) != "connector.sbka.sandbox.facepal.test" {
		t.Fatalf("server saw %q", body)
	}

	other, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	otherDER, _ := x509.CreateCertificate(rand.Reader, &x509.Certificate{SerialNumber: big.NewInt(3), NotBefore: time.Now(),
		NotAfter: time.Now().Add(time.Hour)}, ca, &other.PublicKey, caKey)
	_ = os.WriteFile(certFile, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: otherDER}), 0o644)
	if _, err := k.Certificate(certFile); err == nil {
		t.Fatal("a certificate for another key was accepted")
	}
	_ = k.Close()
	assertNotExtractable(t, c) // after every crypto11 context is closed: the module is process-wide
}

func assertNotExtractable(t *testing.T, c Config) {
	t.Helper()
	p := pkcs11.New(c.Library)
	if p == nil {
		t.Fatal("load module")
	}
	_ = p.Initialize()
	defer func() { _ = p.Finalize() }()
	s, err := p.OpenSession(*c.Slot, pkcs11.CKF_SERIAL_SESSION)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = p.CloseSession(s) }()
	pin, _ := os.ReadFile(c.PinFile)
	_ = p.Login(s, pkcs11.CKU_USER, string(pin))
	_ = p.FindObjectsInit(s, []*pkcs11.Attribute{pkcs11.NewAttribute(pkcs11.CKA_CLASS, pkcs11.CKO_PRIVATE_KEY),
		pkcs11.NewAttribute(pkcs11.CKA_LABEL, c.KeyLabel)})
	objs, _, _ := p.FindObjects(s, 2)
	_ = p.FindObjectsFinal(s)
	if len(objs) != 1 {
		t.Fatalf("%d private keys with the label", len(objs))
	}
	attrs, err := p.GetAttributeValue(s, objs[0], []*pkcs11.Attribute{
		pkcs11.NewAttribute(pkcs11.CKA_SENSITIVE, nil), pkcs11.NewAttribute(pkcs11.CKA_EXTRACTABLE, nil)})
	if err != nil || len(attrs) != 2 || attrs[0].Value[0] != 1 || attrs[1].Value[0] != 0 {
		t.Fatalf("the private key must be sensitive and not extractable: %v %v", attrs, err)
	}
	if _, err := p.GetAttributeValue(s, objs[0], []*pkcs11.Attribute{pkcs11.NewAttribute(pkcs11.CKA_VALUE, nil)}); err == nil {
		t.Fatal("the private key value could be read")
	}
}

func TestAPinFileOthersCanReadIsRefused(t *testing.T) {
	c := config(t, "x")
	open := filepath.Join(t.TempDir(), "pin")
	pin, _ := os.ReadFile(c.PinFile)
	_ = os.WriteFile(open, pin, 0o644)
	c.PinFile = open
	if _, err := Open(c); err == nil {
		t.Fatal("a world-readable PIN file was accepted")
	}
}
