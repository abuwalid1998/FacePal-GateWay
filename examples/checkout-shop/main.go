// Command checkout-shop is a sandbox test website for FacePal's checkout.js (stage Q, Q.4).
//
//	cd web/checkout && npm ci && npm run build
//	FACEPAL_MERCHANT_API=https://sandbox.merchant.api.facepal.example \
//	FACEPAL_TOKEN_URL=https://auth.facepal.example/oauth2/token FACEPAL_CLIENT_ID=mer.sbka.mer_004 \
//	FACEPAL_CLIENT_SECRET_FILE=client.secret FACEPAL_WEBHOOK_SECRET_FILE=webhook.secret \
//	SHOP_TERMINAL_ID=term_004_02 go run ./examples/checkout-shop
//
// Secrets are read from files (your secret store mounts them), never from flags or code. For a
// local stack without the edge, FACEPAL_LOCAL_TENANT and FACEPAL_LOCAL_CLIENT replace OAuth.
package main

import (
	"errors"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/checkout-shop/shop"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := run(log); err != nil {
		log.Error("checkout-shop", "err", err)
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	dist := env("CHECKOUT_DIST", "web/checkout/dist")
	js, err := os.ReadFile(dist + "/checkout.js")
	if err != nil {
		return errors.New("build checkout.js first: cd web/checkout && npm ci && npm run build")
	}
	sri, err := os.ReadFile(dist + "/checkout.js.sri")
	if err != nil {
		return err
	}
	var auth shop.Auth
	if t, c := os.Getenv("FACEPAL_LOCAL_TENANT"), os.Getenv("FACEPAL_LOCAL_CLIENT"); t != "" && c != "" {
		auth = shop.LocalCell{Tenant: t, Client: c}
	} else {
		secret, err := secretFile("FACEPAL_CLIENT_SECRET_FILE")
		if err != nil {
			return err
		}
		auth = &shop.OAuth{TokenURL: os.Getenv("FACEPAL_TOKEN_URL"), ClientID: os.Getenv("FACEPAL_CLIENT_ID"), ClientSecret: secret}
	}
	s := shop.New(shop.Config{
		Merchant:    &shop.Merchant{Base: env("FACEPAL_MERCHANT_API", "https://sandbox.merchant.api.facepal.example"), Auth: auth},
		TerminalID:  os.Getenv("SHOP_TERMINAL_ID"),
		CheckoutJS:  js,
		Integrity:   strings.TrimSpace(string(sri)),
		Version:     env("CHECKOUT_VERSION", "1.0.0"),
		Environment: env("FACEPAL_ENVIRONMENT", "sandbox"),
		Price:       env("SHOP_PRICE", "120.00"),
		Currency:    env("SHOP_CURRENCY", "ILS"),
		Log:         log,
	})
	if secret, err := secretFile("FACEPAL_WEBHOOK_SECRET_FILE"); err == nil {
		s.SetWebhookSecret(secret)
	}
	addr := env("ADDR", "127.0.0.1:8088")
	srv := &http.Server{Addr: addr, Handler: s.Handler(), ReadHeaderTimeout: 5 * time.Second, WriteTimeout: 60 * time.Second}
	log.Info("listening", "addr", addr)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}

func secretFile(name string) (string, error) {
	path := os.Getenv(name)
	if path == "" {
		return "", errors.New(name + " is not set")
	}
	b, err := os.ReadFile(path)
	return strings.TrimSpace(string(b)), err
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}
