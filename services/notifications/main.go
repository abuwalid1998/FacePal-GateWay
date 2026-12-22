// Command notifications is the notification service (stage N, ADR-0018): every message that
// leaves FacePal goes through it. Pushes to the bank's app through FCM and APNs carry a request
// ID and a display line only; webhooks to merchants and bank connectors are signed and retried;
// the dashboard's live monitor streams gateway events over server-sent events.
package main

import (
	"bufio"
	"context"
	"errors"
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
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
	"github.com/abuwalid1998/facepal-gateway/libs/go/vaultclient"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

const serviceName = "notifications"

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
	vault, err := vaultclient.New(os.Getenv("VAULT_CACERT"))
	if err != nil {
		return err
	}
	s := &Service{
		DB: db, Log: log, Now: time.Now,
		Cipher:     &crypto.Transit{Address: env("VAULT_ADDR", "https://vault.vault:8200"), TokenFile: env("VAULT_TOKEN_FILE", "/vault/secrets/token"), Key: env("TRANSIT_KEY", "notifications"), Client: vault},
		AllowLocal: os.Getenv("WEBHOOKS_ALLOW_LOCAL") == "true",
		Push:       map[string]PushSender{},
	}
	s.Webhooks = NewHTTPWebhooks(10*time.Second, s.AllowLocal)
	if f := os.Getenv("FCM_CREDENTIALS_FILE"); f != "" {
		fcm, err := LoadFCM(f, os.Getenv("FCM_BASE_URL"))
		if err != nil {
			return err
		}
		s.Push["fcm"] = fcm
	}
	if f := os.Getenv("APNS_KEY_FILE"); f != "" {
		apns, err := LoadAPNs(f, os.Getenv("APNS_KEY_ID"), os.Getenv("APNS_TEAM_ID"), os.Getenv("APNS_TOPIC"),
			os.Getenv("APNS_BASE_URL"), os.Getenv("APNS_CA_FILE"))
		if err != nil {
			return err
		}
		s.Push["apns"] = apns
	}
	hub := NewHub(500)
	if brokers := os.Getenv("KAFKA_BROKERS"); brokers != "" {
		go func() {
			if err := ConsumeForStream(ctx, strings.Split(brokers, ","), hub, log); err != nil {
				log.Error("kafka", "error", err.Error())
			}
		}()
	}
	if os.Getenv("WORKER_ENABLED") != "false" {
		go s.Run(ctx)
		go housekeeping.Run(ctx, db, log, housekeeping.Outbox, housekeeping.Answers)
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
	stream := &Stream{Hub: hub, StreamFor: 25 * time.Second, Heartbeat: 10 * time.Second}
	// ADR-0052: with WORKLOAD_TLS_DIR the API port needs a caller's SVID named in callers.yaml.
	wl, err := workload.FromEnv(os.Getenv)
	if err != nil {
		return err
	}
	addr := ":" + env("PORT", "8080")
	srv := &http.Server{Addr: addr, Handler: httpkit.Harden(httpkit.DefaultMaxBody, nil)(wl.Authorize(s.Routes(stream))), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "8081"), Handler: mgmtMux, ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmt.ListenAndServe() }()
	errs := make(chan error, 1)
	go func() {
		ready.Store(true)
		log.Info("listening", "addr", addr, "push_platforms", len(s.Push))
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

// databaseURL is DATABASE_URL, with the user and password the Vault agent renders to
// /vault/secrets/db (db.username=..., db.password=...) when that file exists, else DB_USERNAME
// and DB_PASSWORD.
func databaseURL() string {
	u, err := url.Parse(env("DATABASE_URL", "postgres://localhost:5433/notifications"))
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
