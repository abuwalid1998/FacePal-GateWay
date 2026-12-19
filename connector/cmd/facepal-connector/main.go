// Command facepal-connector is the package a bank installs beside its payment core (stage O,
// design 4.10, ADR-0019).
//
//	facepal-connector install --bank-id ID --hsm-slot N --orchestrator-url URL --mode sandbox|live
//	facepal-connector keygen  --config /etc/facepal-connector/connector.yaml
//	facepal-connector run     --config /etc/facepal-connector/connector.yaml
//	facepal-connector version
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter/rest"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/config"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/hsm"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/install"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/server"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/store"
	"github.com/abuwalid1998/facepal-gateway/connector/internal/verify"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
)

// version is set at release: -ldflags "-X main.version=1.0.0".
var version = "dev"

// aeadSuites are the TLS 1.2 suites the connector offers and accepts (ASVS 9.1.3, stage W
// finding W4-03): forward secrecy and AEAD only, no CBC or SHA-1. TLS 1.3 suites are always AEAD.
var aeadSuites = []uint16{
	tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
	tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
	tls.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256, tls.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
}

func main() {
	if len(os.Args) < 2 {
		usage(os.Stderr)
		os.Exit(2)
	}
	var err error
	switch os.Args[1] {
	case "install":
		err = cmdInstall(os.Args[2:], os.Stdout)
	case "keygen":
		err = cmdKeygen(os.Args[2:], os.Stdout)
	case "run":
		err = cmdRun(os.Args[2:])
	case "version", "--version":
		fmt.Println("facepal-connector", version)
	case "help", "-h", "--help":
		usage(os.Stdout)
	default:
		usage(os.Stderr)
		os.Exit(2)
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "facepal-connector:", err)
		os.Exit(1)
	}
}

func usage(w io.Writer) {
	_, _ = fmt.Fprint(w, `facepal-connector: FacePal's bank connector

  install  --bank-id ID --mode sandbox|live --orchestrator-url URL (--hsm-slot N | --hsm-token-label L) [options]
  keygen   --config FILE [--subject CN=...] [--ip A] [--dns NAME]   make the HSM key, print its certificate request
  run      --config FILE
  version
`)
}

type uintFlag struct{ v *uint }

func (u *uintFlag) String() string {
	if u.v == nil {
		return ""
	}
	return fmt.Sprint(*u.v)
}

func (u *uintFlag) Set(s string) error {
	var n uint
	if _, err := fmt.Sscan(s, &n); err != nil {
		return err
	}
	u.v = &n
	return nil
}

type listFlag []string

func (l *listFlag) String() string     { return strings.Join(*l, ",") }
func (l *listFlag) Set(s string) error { *l = append(*l, s); return nil }

func cmdInstall(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("install", flag.ContinueOnError)
	var o install.Options
	var slot uintFlag
	var clients listFlag
	fs.StringVar(&o.BankID, "bank-id", "", "the bank's FacePal tenant ID")
	fs.StringVar(&o.Mode, "mode", "", "sandbox or live")
	fs.Var(&slot, "hsm-slot", "PKCS#11 slot of the bank's HSM")
	fs.StringVar(&o.HSMTokenLabel, "hsm-token-label", "", "PKCS#11 token label (instead of --hsm-slot)")
	fs.StringVar(&o.HSMLibrary, "hsm-library", "", "the HSM vendor's PKCS#11 module (sandbox default: SoftHSM)")
	fs.StringVar(&o.KeyLabel, "key-label", "", "label of the connector's key in the HSM (default facepal-connector)")
	fs.StringVar(&o.OrchestratorURL, "orchestrator-url", "", "the bank's payment orchestrator")
	fs.StringVar(&o.GatewayURL, "gateway-url", "", "FacePal's gateway (default: by mode)")
	fs.StringVar(&o.JWKSURL, "jwks-url", "", "FacePal's public keys (default: the gateway's)")
	fs.StringVar(&o.GatewayCAFile, "gateway-ca-file", "", "trust for the gateway (default: system roots)")
	fs.StringVar(&o.ListenInstructions, "listen-instructions", "", "mutual TLS address for FacePal's instructions (default :8443)")
	fs.StringVar(&o.ListenLocal, "listen-local", "", "address on the bank's network (default 127.0.0.1:8080)")
	fs.StringVar(&o.ListenManagement, "listen-management", "", "health address (default 127.0.0.1:9090)")
	fs.StringVar(&o.ReconciliationBIC, "reconciliation-bic", "", "the bank's BIC: forward reconciliation files (ADR-0035)")
	fs.StringVar(&o.IburaqDir, "iburaq-dir", "", "where the bank's file transfer leaves iBURAQ's reconciliation file")
	fs.Var(&clients, "facepal-client", "accepted FacePal client certificate CN (repeatable)")
	fs.StringVar(&o.Prefix, "prefix", "/", "install under this directory (packaging and tests)")
	fs.BoolVar(&o.Force, "force", false, "replace an existing configuration")
	if err := fs.Parse(args); err != nil {
		return err
	}
	o.HSMSlot, o.FacePalClients, o.Out = slot.v, clients, out
	_, err := install.Run(o)
	return err
}

func hsmConfig(c *config.Config) hsm.Config {
	return hsm.Config{Library: c.HSM.Library, Slot: c.HSM.Slot, TokenLabel: c.HSM.TokenLabel, PinFile: c.HSM.PinFile, KeyLabel: c.HSM.KeyLabel}
}

func cmdKeygen(args []string, out io.Writer) error {
	fs := flag.NewFlagSet("keygen", flag.ContinueOnError)
	path := fs.String("config", "/etc/facepal-connector/connector.yaml", "configuration")
	subject := fs.String("subject", "", "certificate subject (default CN=connector.<bank>.<mode>.facepal.test)")
	var ips, dns listFlag
	fs.Var(&ips, "ip", "IP address the engine reaches the connector at (repeatable)")
	fs.Var(&dns, "dns", "DNS name the engine reaches the connector at (repeatable)")
	if err := fs.Parse(args); err != nil {
		return err
	}
	c, err := config.Load(*path)
	if err != nil {
		return err
	}
	cn := strings.TrimPrefix(*subject, "CN=")
	if cn == "" {
		if c.Mode == config.ModeLive {
			return errors.New("--subject is required in live mode: the subject FacePal registered for the bank")
		}
		cn = "connector." + c.BankID + "." + c.Mode + ".facepal.test"
	}
	var addrs []net.IP
	for _, s := range ips {
		ip := net.ParseIP(s)
		if ip == nil {
			return fmt.Errorf("bad --ip %q", s)
		}
		addrs = append(addrs, ip)
	}
	k, created, err := hsm.Generate(hsmConfig(c))
	if err != nil {
		return err
	}
	defer func() { _ = k.Close() }()
	csr, err := k.CSR(pkix.Name{CommonName: cn}, dns, addrs)
	if err != nil {
		return err
	}
	state := "existing"
	if created {
		state = "new"
	}
	fmt.Fprintf(os.Stderr, "facepal-connector: %s key %q in the HSM; send this request to FacePal:\n", state, c.HSM.KeyLabel)
	_, err = out.Write(csr)
	return err
}

func cmdRun(args []string) error {
	fs := flag.NewFlagSet("run", flag.ContinueOnError)
	path := fs.String("config", "/etc/facepal-connector/connector.yaml", "configuration")
	if err := fs.Parse(args); err != nil {
		return err
	}
	c, err := config.Load(*path)
	if err != nil {
		return err
	}
	log := logging.New(os.Stdout, "facepal-connector")
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	key, err := hsm.Open(hsmConfig(c))
	if err != nil {
		return err
	}
	defer func() { _ = key.Close() }()
	cert, err := key.Certificate(c.TLS.CertificateFile)
	if err != nil {
		return err
	}
	facepalCAs, err := pool(c.TLS.FacePalCAFile)
	if err != nil {
		return err
	}
	var gatewayCAs *x509.CertPool
	if c.Gateway.CAFile != "" {
		if gatewayCAs, err = pool(c.Gateway.CAFile); err != nil {
			return err
		}
	}
	gateway := &http.Client{Timeout: 15 * time.Second, Transport: &http.Transport{
		TLSClientConfig: &tls.Config{Certificates: []tls.Certificate{cert}, RootCAs: gatewayCAs, MinVersion: tls.VersionTLS12, CipherSuites: aeadSuites},
		MaxIdleConns:    10, IdleConnTimeout: 90 * time.Second,
	}}
	st, err := store.Open(c.DataDir)
	if err != nil {
		return err
	}
	defer func() { _ = st.Close() }()
	clients := map[string]bool{}
	for _, n := range c.TLS.FacePalClients {
		clients[n] = true
	}
	jwks := verify.NewJWKS(c.Gateway.JWKSURL, gateway)
	s := &server.Server{
		Verifier: &verify.Verifier{Keys: jwks, Issuer: c.Gateway.Issuer, Audience: c.BankID, Now: time.Now,
			MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second},
		Store: st, Adapter: rest.New(c.Orchestrator.URL, c.Orchestrator.CallbackURL),
		Gateway: gateway, GatewayURL: strings.TrimRight(c.Gateway.URL, "/"), Log: log, Now: time.Now, FacePalClients: clients,
	}
	if r := c.Reconciliation; r.Enabled() {
		// Validate checked the zone. Files are spooled inside data_dir, private to the connector.
		zone, _ := time.LoadLocation(r.TimeZone)
		spool := filepath.Join(c.DataDir, "spool")
		if err := os.MkdirAll(spool, 0o700); err != nil {
			return err
		}
		s.Recon = server.ReconSettings{BIC: r.BIC, IburaqDir: r.IburaqDir, DailyAt: r.DailyAt, Zone: zone, SpoolDir: spool}
	}
	ins := &http.Server{Addr: c.Listen.Instructions, Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(s.InstructionRoutes()), ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 10 * time.Second, WriteTimeout: 30 * time.Second, ErrorLog: slog.NewLogLogger(log.Handler(), slog.LevelWarn),
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, ClientAuth: tls.RequireAndVerifyClientCert,
			ClientCAs: facepalCAs, MinVersion: tls.VersionTLS12, CipherSuites: aeadSuites}}
	// Forwarding a day's reconciliation file now (ADR-0035) answers when FacePal has it: minutes for
	// a big day, so the local listener allows a long answer.
	local := &http.Server{Addr: c.Listen.Local, Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(s.LocalRoutes()), ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout: 10 * time.Second, WriteTimeout: 30 * time.Minute}
	mgmtMux := http.NewServeMux()
	mgmtMux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mgmtMux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		n, err := st.Pending(r.Context())
		if err != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = fmt.Fprintf(w, `{"bank_id":%q,"mode":%q,"version":%q,"results_pending":%d}`, c.BankID, c.Mode, version, n)
	})
	mgmt := &http.Server{Addr: c.Listen.Management, Handler: mgmtMux, ReadHeaderTimeout: 5 * time.Second}

	errc := make(chan error, 3)
	go func() { errc <- ins.ListenAndServeTLS("", "") }()
	go func() { errc <- local.ListenAndServe() }()
	go func() { errc <- mgmt.ListenAndServe() }()
	go s.Run(ctx)
	log.Info("connector started", "bank_id", c.BankID, "mode", c.Mode, "version", version,
		"instructions", c.Listen.Instructions, "local", c.Listen.Local)
	select {
	case <-ctx.Done():
	case err = <-errc:
	}
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for _, srv := range []*http.Server{ins, local, mgmt} {
		_ = srv.Shutdown(shutdown)
	}
	if errors.Is(err, http.ErrServerClosed) {
		return nil
	}
	return err
}

func pool(file string) (*x509.CertPool, error) {
	raw, err := os.ReadFile(file)
	if err != nil {
		return nil, err
	}
	p := x509.NewCertPool()
	if !p.AppendCertsFromPEM(raw) {
		return nil, fmt.Errorf("%s: no certificate", file)
	}
	return p, nil
}
