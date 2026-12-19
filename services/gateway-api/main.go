// Command gateway-api is gateway-v1 in a cell (stage U, ADR-0026): the bank dashboard's API.
// It accepts only the bank's dashboard client, verifies the signed acting user and checker on
// every action, and forwards to the cell service that owns the operation.
package main

import (
	"bufio"
	"context"
	_ "embed"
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

	"github.com/abuwalid1998/facepal-gateway/libs/go/actor"
	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/telemetry"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/jackc/pgx/v5/pgxpool"
	"gopkg.in/yaml.v3"
)

const serviceName = "gateway-api"

//go:embed upstreams.yaml
var upstreamsYAML []byte

func loadUpstreams() (map[string]Upstream, error) {
	var ups map[string]Upstream
	err := yaml.Unmarshal(upstreamsYAML, &ups)
	return ups, err
}

func main() {
	log := logging.New(os.Stdout, serviceName)
	if err := run(log); err != nil {
		log.Error("stopped", "error", err.Error())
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
	cell := env("FACEPAL_CELL", "cell-01")
	list, err := tenants.Load(env("FACEPAL_TENANTS_DIR", "/etc/facepal/tenants"))
	if err != nil {
		return err
	}
	keys, err := actor.KeysFromTenants(list)
	if err != nil {
		return err
	}
	byID := map[string]tenants.Tenant{}
	for _, t := range list {
		byID[t.ID] = t
	}
	ops, err := loadOperations()
	if err != nil {
		return err
	}
	ups, err := loadUpstreams()
	if err != nil {
		return err
	}
	db, err := pgxpool.New(ctx, databaseURL())
	if err != nil {
		return err
	}
	defer db.Close()
	replay := actor.PgReplay{Pool: db}
	if err := replay.Migrate(ctx); err != nil {
		return err
	}
	go func() {
		t := time.NewTicker(time.Minute)
		defer t.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case now := <-t.C:
				if err := replay.Sweep(ctx, now); err != nil {
					log.Warn("replay sweep", "error", err.Error())
				}
			}
		}
	}()
	template := env("UPSTREAM_URL", "http://{service}:8080")
	// ADR-0052: with WORKLOAD_TLS_DIR, the API port needs a caller's SVID and every forward
	// presents ours and checks the owner's.
	wl, err := workload.FromEnv(os.Getenv)
	if err != nil {
		return err
	}
	transport := http.DefaultTransport
	if wl.Enabled() {
		transport = wl.ContextTransport()
	}
	g := &Gateway{
		Cell:      cell,
		Tenants:   byID,
		Verifier:  &actor.Verifier{Keys: keys, Replay: replay},
		Ops:       ops,
		Upstreams: ups,
		Resolve: func(service string) string {
			return strings.NewReplacer("{service}", service, "{cell}", cell).Replace(template)
		},
		Transport: transport,
		Workload:  wl,
		Log:       log,
	}
	var ready atomic.Bool
	mgmt := http.NewServeMux()
	mgmt.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
	mgmt.HandleFunc("GET /readyz", func(w http.ResponseWriter, r *http.Request) {
		if !ready.Load() || db.Ping(r.Context()) != nil {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		w.WriteHeader(http.StatusOK)
	})
	api := &http.Server{
		Addr: ":" + env("PORT", "8080"),
		Handler: wl.Authorize(httpkit.Harden(httpkit.DefaultMaxBody, nil)(
			telemetry.Handler(httpkit.Chain(g, httpkit.Trace, httpkit.RequireIdempotencyKey), serviceName))),
		ReadHeaderTimeout: 5 * time.Second,
	}
	mg := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "8081"), Handler: mgmt, ReadHeaderTimeout: 5 * time.Second}
	errs := make(chan error, 2)
	go func() { errs <- wl.Serve(api) }()
	go func() { errs <- mg.ListenAndServe() }()
	ready.Store(true)
	log.Info("serving", "cell", cell, "banks", len(byID))
	select {
	case <-ctx.Done():
	case err := <-errs:
		if !errors.Is(err, http.ErrServerClosed) {
			return err
		}
	}
	ready.Store(false)
	shut, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	_ = api.Shutdown(shut)
	_ = mg.Shutdown(shut)
	return flush(shut)
}

// databaseURL is DATABASE_URL with the user and password the Vault agent renders to
// /vault/secrets/db, else DB_USERNAME and DB_PASSWORD (as in services/notifications).
func databaseURL() string {
	u, err := url.Parse(env("DATABASE_URL", "postgres://localhost:5433/gateway_api"))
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
