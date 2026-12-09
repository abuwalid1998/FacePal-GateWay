// Command seed loads the synthetic sandbox data into a running local stack (make dev):
// Avro schemas into the schema registry, and tenants, merchants and customers into every
// simulator listed in SEED_TARGETS. Each target is optional, so the job works as stages land.
package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

func main() {
	root := env("FACEPAL_ROOT", ".")
	data, err := seed.Load(root)
	if err == nil {
		err = data.Validate()
	}
	if err != nil {
		fail("seed data invalid", err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	if url := os.Getenv("SCHEMA_REGISTRY_URL"); url != "" {
		schemas, err := seed.EventSchemas(root)
		if err != nil {
			fail("reading event schemas", err)
		}
		for subject, schema := range schemas {
			body, _ := json.Marshal(map[string]string{"schema": schema})
			if err := post(ctx, url+"/subjects/"+subject+"/versions", "application/vnd.schemaregistry.v1+json", body); err != nil {
				fail("registering "+subject, err)
			}
		}
		slog.Info("schemas registered", "count", len(schemas))
	}
	body, _ := json.Marshal(data)
	for _, target := range strings.Split(os.Getenv("SEED_TARGETS"), ",") {
		if target = strings.TrimSpace(target); target == "" {
			continue
		}
		if err := post(ctx, strings.TrimRight(target, "/")+"/admin/seed", "application/json", body); err != nil {
			fail("seeding "+target, err)
		}
		slog.Info("seeded", "target", target, "tenants", len(data.Tenants),
			"merchants", len(data.Merchants), "customers", len(data.Customers))
	}
}

// post retries until the target is up. The Idempotency-Key is the hash of the body, so a
// repeated seed with the same data is a no-op.
func post(ctx context.Context, url, contentType string, body []byte) error {
	sum := sha256.Sum256(body)
	key := "seed-" + hex.EncodeToString(sum[:16])
	var last error
	for wait := time.Second; ; wait = min(wait*2, 10*time.Second) {
		req, _ := http.NewRequestWithContext(ctx, http.MethodPost, url, bytes.NewReader(body))
		req.Header.Set("Content-Type", contentType)
		req.Header.Set("Idempotency-Key", key)
		resp, err := http.DefaultClient.Do(req)
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode < 300 {
				return nil
			}
			err = fmt.Errorf("status %d", resp.StatusCode)
		}
		last = err
		select {
		case <-ctx.Done():
			return fmt.Errorf("%w (last: %v)", ctx.Err(), last)
		case <-time.After(wait):
		}
	}
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func fail(msg string, err error) {
	slog.Error(msg, "error", err)
	os.Exit(1)
}
