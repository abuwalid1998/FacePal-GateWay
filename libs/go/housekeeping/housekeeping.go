// Package housekeeping removes what a Go service's shared tables no longer need (ADR-0084), as
// service-kit-data's Housekeeping does for the Kotlin services: events long since read by the
// outbox connector, and answers kept for Idempotency-Key repeats (24 hours in the contracts).
package housekeeping

import (
	"context"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
)

const (
	KeepEvents  = 7 * 24 * time.Hour // longer than any outage of Kafka we would leave unrepaired
	KeepAnswers = 48 * time.Hour     // twice what the contracts promise
	batch       = 1000               // small, so no payment waits for a lock
)

// Outbox and Answers name the two tables; a service passes those it has.
const (
	Outbox  = `DELETE FROM outbox WHERE id IN (SELECT id FROM outbox WHERE created_at < $1 LIMIT $2)`
	Answers = `DELETE FROM idempotency_keys WHERE (scope, idem_key) IN
		(SELECT scope, idem_key FROM idempotency_keys WHERE created_at < $1 LIMIT $2)`
)

// Run sweeps every hour until ctx ends. A failed sweep is logged and tried again the next hour.
func Run(ctx context.Context, db *pgxpool.Pool, log *slog.Logger, tables ...string) {
	t := time.NewTicker(time.Hour)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
			if err := Sweep(ctx, db, time.Now(), tables...); err != nil && ctx.Err() == nil {
				log.WarnContext(ctx, "housekeeping failed", "error", err.Error())
			}
		}
	}
}

// Sweep deletes everything old enough at now.
func Sweep(ctx context.Context, db *pgxpool.Pool, now time.Time, tables ...string) error {
	for _, q := range tables {
		keep := KeepAnswers
		if q == Outbox {
			keep = KeepEvents
		}
		for {
			tag, err := db.Exec(ctx, q, now.Add(-keep), batch)
			if err != nil {
				return err
			}
			if tag.RowsAffected() < batch {
				break
			}
		}
	}
	return nil
}
