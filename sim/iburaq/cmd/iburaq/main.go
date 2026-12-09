// Command iburaq is the iBURAQ simulator (stage I): pacs.008 in, pacs.002 out, pacs.028
// inquiries, scenario switches and a daily reconciliation file. Synthetic use only.
package main

import (
	"context"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/sim/iburaq"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
)

func main() {
	log := logging.New(os.Stdout, "iburaq-sim")
	delay, err := time.ParseDuration(env("ANSWER_DELAY", "150ms"))
	if err != nil {
		log.Error("ANSWER_DELAY", "error", err.Error())
		os.Exit(1)
	}
	// PARTICIPANTS: "SBKAPS22=http://bank-sim:8091/iburaq/pacs.002,..."; DEFAULT_CALLBACK for the rest.
	callbacks := map[string]string{}
	for _, p := range strings.Split(os.Getenv("PARTICIPANTS"), ",") {
		if bic, url, ok := strings.Cut(strings.TrimSpace(p), "="); ok {
			callbacks[bic] = url
		}
	}
	def := env("DEFAULT_CALLBACK", "http://localhost:8091/iburaq/pacs.002")
	sim := iburaq.NewSim(iburaq.Config{
		Callback: func(bic string) string {
			if u, ok := callbacks[bic]; ok {
				return u
			}
			return def
		},
		AnswerDelay: delay, ReconDir: env("RECON_DIR", "/tmp/iburaq-recon"), ReconAt: env("RECON_AT", "00:00"), Log: log,
	})
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	go sim.RunReconSchedule(ctx)
	srv := &http.Server{Addr: ":" + env("PORT", "8092"), Handler: sim.Routes(), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "9092"), Handler: simkit.Management(), ReadHeaderTimeout: 5 * time.Second}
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
