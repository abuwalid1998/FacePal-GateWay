// Command signin is the sign-in simulator (stage U): OpenID Connect and OAuth 2.0 client
// credentials as Keycloak serves them to the bank dashboards and the gateway's clients.
//
//	BASE_URL      the issuers' base, e.g. http://127.0.0.1:8105 (default http://127.0.0.1:$PORT)
//	CLIENTS_FILE  JSON: [{"id","secret_file","redirect_uris":[...],"audience"}]; secrets are files
//	              made at test time, never committed
package main

import (
	"context"
	"encoding/json"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
	"github.com/abuwalid1998/facepal-gateway/sim/signin"
)

func main() {
	log := logging.New(os.Stdout, "signin-sim")
	clients, err := load(os.Getenv("CLIENTS_FILE"))
	if err != nil {
		log.Error("clients", "error", err.Error())
		os.Exit(1)
	}
	port := env("PORT", "8105")
	s, err := signin.New(env("BASE_URL", "http://127.0.0.1:"+port), clients)
	if err != nil {
		log.Error("start", "error", err.Error())
		os.Exit(1)
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	srv := &http.Server{Addr: ":" + port, Handler: s.Routes(), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "9105"), Handler: simkit.Management(), ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmt.ListenAndServe() }()
	go func() {
		<-ctx.Done()
		_ = srv.Shutdown(context.Background())
		_ = mgmt.Shutdown(context.Background())
	}()
	log.Info("listening", "addr", srv.Addr, "clients", len(clients))
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Error("server", "error", err.Error())
		os.Exit(1)
	}
}

func load(path string) ([]signin.Client, error) {
	if path == "" {
		return nil, nil
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var in []struct {
		signin.Client
		SecretFile string `json:"secret_file"`
	}
	if err := json.Unmarshal(raw, &in); err != nil {
		return nil, err
	}
	out := make([]signin.Client, 0, len(in))
	for _, c := range in {
		secret, err := os.ReadFile(c.SecretFile)
		if err != nil {
			return nil, err
		}
		c.Secret = strings.TrimSpace(string(secret))
		out = append(out, c.Client)
	}
	return out, nil
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
