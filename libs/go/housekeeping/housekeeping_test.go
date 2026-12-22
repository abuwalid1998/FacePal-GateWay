package housekeeping

import (
	"context"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/abuwalid1998/facepal-gateway/libs/go/pgtest"
)

func Test_B1_events_are_kept_for_a_week_and_answers_for_two_days(t *testing.T) {
	ctx := context.Background()
	db, err := pgxpool.New(ctx, pgtest.URL(t, "housekeeping"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	now := time.Now()
	for _, q := range []string{
		`CREATE TABLE outbox (id TEXT PRIMARY KEY, created_at TIMESTAMPTZ NOT NULL)`,
		`CREATE TABLE idempotency_keys (scope TEXT, idem_key TEXT, created_at TIMESTAMPTZ NOT NULL, PRIMARY KEY (scope, idem_key))`,
	} {
		if _, err := db.Exec(ctx, q); err != nil {
			t.Fatal(err)
		}
	}
	put := func(id string, age time.Duration, n int) {
		for _, q := range []string{
			`INSERT INTO outbox SELECT $1 || i, $2 FROM generate_series(1, $3) i`,
			`INSERT INTO idempotency_keys SELECT 's', $1 || i, $2 FROM generate_series(1, $3) i`,
		} {
			if _, err := db.Exec(ctx, q, id, now.Add(-age), n); err != nil {
				t.Fatal(err)
			}
		}
	}
	put("day", 25*time.Hour, 1)
	put("three", 72*time.Hour, 1)
	put("old", 8*24*time.Hour, 2*batch)
	if err := Sweep(ctx, db, now, Outbox, Answers); err != nil {
		t.Fatal(err)
	}
	var events, answers int
	if err := db.QueryRow(ctx, `SELECT (SELECT count(*) FROM outbox), (SELECT count(*) FROM idempotency_keys)`).Scan(&events, &answers); err != nil {
		t.Fatal(err)
	}
	if events != 2 || answers != 1 {
		t.Fatalf("kept %d events and %d answers, want 2 and 1", events, answers)
	}
}
