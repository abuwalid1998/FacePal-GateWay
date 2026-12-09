package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"embed"
	"encoding/hex"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgxpool"
)

//go:embed migrations/*.sql
var migrations embed.FS

// Migrate applies the embedded migrations in name order, each once.
func Migrate(ctx context.Context, db *pgxpool.Pool) error {
	if _, err := db.Exec(ctx, `CREATE TABLE IF NOT EXISTS schema_migrations (
		version VARCHAR(80) PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())`); err != nil {
		return err
	}
	files, err := migrations.ReadDir("migrations")
	if err != nil {
		return err
	}
	sort.Slice(files, func(i, j int) bool { return files[i].Name() < files[j].Name() })
	for _, f := range files {
		var done bool
		if err := db.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM schema_migrations WHERE version = $1)`, f.Name()).Scan(&done); err != nil {
			return err
		}
		if done {
			continue
		}
		sql, err := migrations.ReadFile("migrations/" + f.Name())
		if err != nil {
			return err
		}
		if _, err := db.Exec(ctx, string(sql)); err != nil {
			return fmt.Errorf("%s: %w", f.Name(), err)
		}
		if _, err := db.Exec(ctx, `INSERT INTO schema_migrations (version) VALUES ($1) ON CONFLICT DO NOTHING`, f.Name()); err != nil {
			return err
		}
	}
	return nil
}

const crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

// NewID returns prefix + "_" + a 26-character ULID (ADR-0005): 48 bits of milliseconds, then
// 80 random bits, Crockford base32.
func NewID(prefix string, now time.Time) string {
	var b [16]byte
	ms := uint64(now.UnixMilli())
	for i := 0; i < 6; i++ {
		b[i] = byte(ms >> (40 - 8*i))
	}
	_, _ = rand.Read(b[6:])
	var out [26]byte
	// 128 bits as 26 base32 digits, most significant first (the first digit holds 3 bits).
	hi := uint64(b[0])<<56 | uint64(b[1])<<48 | uint64(b[2])<<40 | uint64(b[3])<<32 | uint64(b[4])<<24 | uint64(b[5])<<16 | uint64(b[6])<<8 | uint64(b[7])
	lo := uint64(b[8])<<56 | uint64(b[9])<<48 | uint64(b[10])<<40 | uint64(b[11])<<32 | uint64(b[12])<<24 | uint64(b[13])<<16 | uint64(b[14])<<8 | uint64(b[15])
	for i := 25; i >= 0; i-- {
		out[i] = crockford[lo&31]
		lo = lo>>5 | hi<<59
		hi >>= 5
	}
	return prefix + "_" + string(out[:])
}

// errConflict: the Idempotency-Key was used before for a different request.
var errConflict = errors.New("idempotency conflict")

// idempotent runs fn once per (scope, key) inside one transaction: a repeat with the same
// fingerprint gets the first answer, another fingerprint errConflict. If fn fails, nothing is
// remembered and the caller may retry.
func idempotent(ctx context.Context, db *pgxpool.Pool, scope, key, tenant, fingerprint string, now time.Time,
	fn func(pgx.Tx) (int, []byte, error),
) (int, []byte, error) {
	if len(key) > 180 {
		h := sha256.Sum256([]byte(key))
		key = "sha256:" + hex.EncodeToString(h[:])
	}
	fp := sha256.Sum256([]byte(fingerprint))
	fps := hex.EncodeToString(fp[:])
	var status int
	var body []byte
	err := pgx.BeginFunc(ctx, db, func(tx pgx.Tx) error {
		tag, err := tx.Exec(ctx, `INSERT INTO idempotency_keys (scope, idem_key, tenant_id, fingerprint, created_at)
			VALUES ($1, $2, $3, $4, $5) ON CONFLICT DO NOTHING`, scope, key, tenant, fps, now)
		if err != nil {
			return err
		}
		if tag.RowsAffected() == 0 {
			var oldFp, oldTenant string
			var oldStatus *int
			var oldBody *string
			if err := tx.QueryRow(ctx, `SELECT fingerprint, tenant_id, status, body FROM idempotency_keys
				WHERE scope = $1 AND idem_key = $2`, scope, key).Scan(&oldFp, &oldTenant, &oldStatus, &oldBody); err != nil {
				return err
			}
			if oldFp != fps || oldTenant != tenant || oldStatus == nil {
				return errConflict
			}
			status = *oldStatus
			if oldBody != nil {
				body = []byte(*oldBody)
			}
			return nil
		}
		if status, body, err = fn(tx); err != nil {
			return err
		}
		_, err = tx.Exec(ctx, `UPDATE idempotency_keys SET status = $3, body = $4 WHERE scope = $1 AND idem_key = $2`,
			scope, key, status, string(body))
		return err
	})
	return status, body, err
}

// outbox writes an event in the caller's transaction; Debezium publishes it (ADR-0013).
func outbox(ctx context.Context, tx pgx.Tx, topic, tenant, aggregate, eventType string, payload []byte, now time.Time) error {
	_, err := tx.Exec(ctx, `INSERT INTO outbox (id, topic, tenant_id, aggregate_id, event_type, payload, created_at)
		VALUES ($1, $2, $3, $4, $5, $6, $7)`, NewID("evt", now), topic, tenant, aggregate, eventType, string(payload), now)
	return err
}

func isUniqueViolation(err error) bool {
	var pe *pgconn.PgError
	return errors.As(err, &pe) && pe.Code == "23505"
}

// redact keeps an error message short and free of URLs and tokens before it is stored.
func redact(err error) string {
	if err == nil {
		return ""
	}
	s := err.Error()
	if i := strings.Index(s, ": "); i > 0 && strings.Contains(s[:i], "://") {
		s = s[i+2:] // url.Error puts the URL first
	}
	if len(s) > 80 {
		s = s[:80]
	}
	return s
}
