// Command webhook-receiver is a minimal merchant endpoint for FacePal webhooks.
//
//	FACEPAL_WEBHOOK_SECRET=whsec_... go run ./examples/webhook-receiver
//
// The secret is the one shown once with your sandbox keys. Keep it in your secret store, not in code.
package main

import (
	"errors"
	"log/slog"
	"net/http"
	"os"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
)

func main() {
	secret := os.Getenv("FACEPAL_WEBHOOK_SECRET")
	if secret == "" {
		slog.Error("set FACEPAL_WEBHOOK_SECRET")
		os.Exit(2)
	}
	addr := os.Getenv("ADDR")
	if addr == "" {
		addr = ":8080"
	}
	rc := &webhook.Receiver{Secret: secret, Handle: func(e webhook.Event) error {
		// Store the event, then act on it: mark the order paid on merchant.credited,
		// shipped goods are final on payment.final, show a failure on bank.rejected.
		slog.Info("event", "id", e.ID, "type", e.Type, "payment_id", e.PaymentID, "status", e.Status)
		return nil
	}}
	mux := http.NewServeMux()
	mux.Handle("/hooks", rc)
	srv := &http.Server{Addr: addr, Handler: mux, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second}
	slog.Info("listening", "addr", addr)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		slog.Error("server", "err", err)
		os.Exit(1)
	}
}
