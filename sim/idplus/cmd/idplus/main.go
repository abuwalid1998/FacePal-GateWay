// Command idplus is the iDplus simulator (stage I). Synthetic identities only.
package main

import (
	"context"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/sim/idplus"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

func main() {
	log := logging.New(os.Stdout, "idplus-sim")
	s := idplus.New()
	if root := os.Getenv("FACEPAL_ROOT"); root != "" {
		d, err := seed.Load(root)
		if err == nil {
			err = s.Load(d)
		}
		if err != nil {
			log.Error("seed data", "error", err.Error())
			os.Exit(1)
		}
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	srv := &http.Server{Addr: ":" + env("PORT", "8093"), Handler: s.Routes(), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "9093"), Handler: simkit.Management(), ReadHeaderTimeout: 5 * time.Second}
	go func() { _ = mgmt.ListenAndServe() }()
	go func() {
		<-ctx.Done()
		_ = srv.Shutdown(context.Background())
		_ = mgmt.Shutdown(context.Background())
	}()
	log.Info("listening", "addr", srv.Addr)
	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Error("server", "error", err.Error())
		os.Exit(1)
	}
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
