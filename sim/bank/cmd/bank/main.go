// Command bank is the bank simulator (stage I): customer accounts with balances, holds and
// limits for every sandbox bank, pacs.008 to the iBURAQ simulator, results back to FacePal.
package main

import (
	"context"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/logging"
	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/sim/bank"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

func main() {
	log := logging.New(os.Stdout, "bank-sim")
	limit, err := money.Parse(env("FACEPAL_LIMIT", "500.00"), "ILS")
	if err != nil {
		log.Error("FACEPAL_LIMIT", "error", err.Error())
		os.Exit(1)
	}
	b := bank.NewBank(bank.Config{IburaqURL: env("IBURAQ_URL", "http://localhost:8092"), FacePalLimit: limit.Minor, Log: log})
	if root := os.Getenv("FACEPAL_ROOT"); root != "" {
		d, err := seed.Load(root)
		// Stage W (ADR-0051): LOAD_CUSTOMERS=n adds n synthetic payers at LOAD_BANK (sbkb).
		if n := os.Getenv("LOAD_CUSTOMERS"); err == nil && n != "" {
			var pop []seed.Customer
			var count int
			if count, err = strconv.Atoi(n); err == nil {
				pop, err = d.LoadPopulation(env("LOAD_BANK", "sbkb"), count)
			}
			d.Customers = append(d.Customers, pop...)
		}
		if err == nil {
			err = b.Load(d)
		}
		if err != nil {
			log.Error("seed data", "error", err.Error())
			os.Exit(1)
		}
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()
	srv := &http.Server{Addr: ":" + env("PORT", "8091"), Handler: b.Routes(), ReadHeaderTimeout: 5 * time.Second}
	mgmt := &http.Server{Addr: ":" + env("MANAGEMENT_PORT", "9091"), Handler: simkit.Management(), ReadHeaderTimeout: 5 * time.Second}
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
