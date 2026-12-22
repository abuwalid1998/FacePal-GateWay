// Command token-service is component 13 (stage T, ADR-0025): it turns an issuer's
// push-provisioning payload into a network token at Visa or Mastercard, keeps only an encrypted
// reference to it, and pays from it through the merchant's acquirer as the transaction
// engine's card rail. It runs alone in the `pci` namespace.
package main

import (
	"bufio"
	"context"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/libs/go/housekeeping"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"github.com/abuwalid1998/facepal-gateway/libs/go/vaultclient"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/services/token-service/crypto"
)

const serviceName = "token-service"

func main() {
	log := logging.New(os.Stdout, serviceName)
	if err := run(log); err != nil {
		log.Error("stopped", "error", redact(err))
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	flush, err := telemetry.Setup(ctx, serviceName)
	if err != nil {
		return err
	}
	db, err := pgxpool.New(ctx, databaseURL())
	if err != nil {
		return err
	}
	defer db.Close()
	if err := Migrate(ctx, db); err != nil {
		return err
	}
	// ADR-0052: with WORKLOAD_TLS_DIR the API port needs a caller's SVID; the card schemes then
	// reach their notification paths on SCHEME_PORT, with their own signatures.
	wl, err := workload.FromEnv(os.Getenv)
	if err != nil {
		return err
	}
	s, err := configure(db, log, wl)
	if err != nil {
		return err
	}
	if os.Getenv("WORKER_ENABLED") != "false" {
		go s.Run(ctx, time.Second)
		go housekeeping.Run(ctx, db, log, housekeeping.Answers)
	}

	var ready atomic.Bool
	mgmtMux := http.NewServeMux()
	mgmtMux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mgmtMux.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if !ready.Load() || db.Ping(r.Context()) != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	addr := ":" + env("PORT", "8080")
	srv := &http.Server{Addr: addr, Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(wl.Authorize(s.Routes())), ReadHeaderTimeout: 5 * time.Second}
	if wl.Enabled() {
		schemes := &http.Server{Addr: ":" + env("SCHEME_PORT", "8082"), Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(schemeOnly(s.Routes())),
			ReadHeaderTimeout: 5 * time.Second}
		go func() { _ = schemes.ListenAndServe() }()
	}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "8081"), Handler: mgmtMux, ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmt.ListenAndServe() }()
	errs := make(chan error, 1)
	go func() {
		ready.Store(true)
		log.Info("listening", "addr", addr, "schemes", len(s.Schemes))
		if err := wl.Serve(srv); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errs <- err
		}
	}()
	select {
	case <-ctx.Done():
	case err := <-errs:
		return err
	}
	ready.Store(false)
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdown)
	_ = mgmt.Shutdown(shutdown)
	return flush(shutdown)
}

// configure builds the service from the environment. Secrets come from files the Vault agent
// renders, never from variables.
func configure(db *pgxpool.Pool, log *slog.Logger, wl *workload.Workload) (*Service, error) {
	schemeHTTP, err := mtlsClient("SCHEME", 10*time.Second)
	if err != nil {
		return nil, err
	}
	acquirerHTTP, err := mtlsClient("ACQUIRER", 10*time.Second)
	if err != nil {
		return nil, err
	}
	vault, err := vaultclient.New(os.Getenv("VAULT_CACERT"))
	if err != nil {
		return nil, err
	}
	s := &Service{
		DB: db, Log: log, Now: time.Now, Lease: 30 * time.Second,
		Cipher:      &crypto.Transit{Address: env("VAULT_ADDR", "https://vault.vault:8200"), TokenFile: env("VAULT_TOKEN_FILE", "/vault/secrets/token"), Key: env("TRANSIT_KEY", "token-service"), Client: vault},
		Schemes:     map[string]Scheme{},
		Acquirer:    &Acquirer{HTTP: acquirerHTTP},
		ResultsHTTP: &http.Client{Timeout: 10 * time.Second},
	}
	if base := os.Getenv("VTS_BASE_URL"); base != "" {
		secret, err := readSecret("VTS_SHARED_SECRET_FILE")
		if err != nil {
			return nil, err
		}
		apiKey, err := readSecret("VTS_API_KEY_FILE")
		if err != nil {
			return nil, err
		}
		s.VTSSecret = secret
		s.Schemes["visa"] = &VTS{BaseURL: base, APIKey: string(apiKey), Secret: secret, ClientID: env("VTS_CLIENT_APP_ID", "facepal"), HTTP: schemeHTTP, Now: time.Now}
	}
	if base := os.Getenv("MDES_BASE_URL"); base != "" {
		pemBytes, err := readSecret("MDES_SIGNING_KEY_FILE")
		if err != nil {
			return nil, err
		}
		key, err := rsaKey(pemBytes)
		if err != nil {
			return nil, err
		}
		s.Schemes["mastercard"] = &MDES{BaseURL: base, TokenRequestorID: os.Getenv("MDES_TOKEN_REQUESTOR_ID"), HTTP: schemeHTTP,
			Signer: schemeauth.OAuth1{ConsumerKey: os.Getenv("MDES_CONSUMER_KEY"), Key: key, Now: time.Now}}
	}
	ts, err := tenants.Load(env("TENANTS_DIR", "/etc/facepal/tenants"))
	if err != nil {
		return nil, err
	}
	// CARD_RESULTS_URL names the engine; {cell} is the cell of the card holder's bank.
	results := env("CARD_RESULTS_URL", "http://transaction-engine.{cell}:8080/internal/v1/card-results")
	acquirers, cells := map[string]string{}, map[string]string{}
	for _, t := range ts {
		acquirers[t.ID] = strings.TrimRight(t.Cards.AcquirerURL, "/")
		cells[t.ID] = t.Cell
	}
	s.AcquirerURL = func(tenant string) string { return acquirers[tenant] }
	s.Results = func(tenant string) string {
		if cells[tenant] == "" {
			return ""
		}
		return strings.ReplaceAll(results, "{cell}", cells[tenant])
	}
	if wl.Enabled() {
		urls := map[string]string{}
		for tenant, cell := range cells {
			if cell != "" {
				urls[tenant] = s.Results(tenant)
			}
		}
		engines, err := engineFor(wl, urls, cells)
		if err != nil {
			return nil, err
		}
		s.ResultsHTTP = &http.Client{Timeout: 10 * time.Second, Transport: resultsTransport(wl, engines)}
	}
	return s, nil
}

func readSecret(envName string) ([]byte, error) {
	f := os.Getenv(envName)
	if f == "" {
		return nil, fmt.Errorf("%s is not set", envName)
	}
	b, err := os.ReadFile(f)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", envName, err)
	}
	return []byte(strings.TrimSpace(string(b))), nil
}

func rsaKey(b []byte) (*rsa.PrivateKey, error) {
	blk, _ := pem.Decode(b)
	if blk == nil {
		return nil, fmt.Errorf("MDES signing key: not PEM")
	}
	k, err := x509.ParsePKCS8PrivateKey(blk.Bytes)
	if err != nil {
		if rk, err2 := x509.ParsePKCS1PrivateKey(blk.Bytes); err2 == nil {
			return rk, nil
		}
		return nil, fmt.Errorf("MDES signing key: %w", err)
	}
	rk, ok := k.(*rsa.PrivateKey)
	if !ok {
		return nil, fmt.Errorf("MDES signing key: not RSA")
	}
	return rk, nil
}

// mtlsClient uses <PREFIX>_CERT_FILE, _KEY_FILE and _CA_FILE when set (mutual TLS to the
// schemes or the acquirers); plain HTTP clients are for the sandbox simulator only.
func mtlsClient(prefix string, timeout time.Duration) (*http.Client, error) {
	cert, key, ca := os.Getenv(prefix+"_CERT_FILE"), os.Getenv(prefix+"_KEY_FILE"), os.Getenv(prefix+"_CA_FILE")
	if cert == "" && ca == "" {
		return &http.Client{Timeout: timeout}, nil
	}
	cfg := &tls.Config{MinVersion: tls.VersionTLS12}
	if cert != "" {
		pair, err := tls.LoadX509KeyPair(cert, key)
		if err != nil {
			return nil, fmt.Errorf("%s certificate: %w", prefix, err)
		}
		cfg.Certificates = []tls.Certificate{pair}
	}
	if ca != "" {
		b, err := os.ReadFile(ca)
		if err != nil {
			return nil, err
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(b) {
			return nil, fmt.Errorf("%s CA: no certificates", prefix)
		}
		cfg.RootCAs = pool
	}
	return &http.Client{Timeout: timeout, Transport: &http.Transport{TLSClientConfig: cfg}}, nil
}

// databaseURL is DATABASE_URL, with the user and password the Vault agent renders to
// /vault/secrets/db (db.username=..., db.password=...) when that file exists.
func databaseURL() string {
	u, err := url.Parse(env("DATABASE_URL", "postgres://localhost:5433/token_service"))
	if err != nil {
		return ""
	}
	user, pass := os.Getenv("DB_USERNAME"), os.Getenv("DB_PASSWORD")
	if f, err := os.Open(env("DB_CREDENTIALS_FILE", "/vault/secrets/db")); err == nil {
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			k, v, _ := strings.Cut(strings.TrimSpace(sc.Text()), "=")
			switch strings.TrimSpace(k) {
			case "db.username":
				user = strings.TrimSpace(v)
			case "db.password":
				pass = strings.TrimSpace(v)
			}
		}
		_ = f.Close()
	}
	if user != "" {
		u.User = url.UserPassword(user, pass)
	}
	return u.String()
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
