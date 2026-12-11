// Package store is the connector's local state in SQLite (design 4.10): the jti of every
// instruction it accepted, so a replay is refused, the bank's results until FacePal has them, and
// which reconciliation files FacePal has loaded (ADR-0035).
package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite" // pure Go: no C library to install beside the connector
)

type Store struct {
	db  *sql.DB
	Now func() time.Time
}

// Open creates the database file (mode 0600) in dir, which must not be readable by others.
func Open(dir string) (*Store, error) {
	if fi, err := os.Stat(dir); err != nil {
		return nil, err
	} else if fi.Mode().Perm()&0o077 != 0 {
		return nil, fmt.Errorf("%s must be private to the connector (mode 0700)", dir)
	}
	path := filepath.Join(dir, "connector.db")
	f, err := os.OpenFile(path, os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return nil, err
	}
	_ = f.Close()
	db, err := sql.Open("sqlite", "file:"+path+"?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=synchronous(FULL)")
	if err != nil {
		return nil, err
	}
	db.SetMaxOpenConns(1) // one writer; SQLite serialises anyway
	s := &Store{db: db, Now: time.Now}
	_, err = db.Exec(`
		CREATE TABLE IF NOT EXISTS replay (jti TEXT PRIMARY KEY, expires_at INTEGER NOT NULL, seen_at INTEGER NOT NULL);
		CREATE TABLE IF NOT EXISTS results (
			id TEXT PRIMARY KEY, body TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
			next_at INTEGER NOT NULL, done_at INTEGER, last_status INTEGER, created_at INTEGER NOT NULL);
		CREATE INDEX IF NOT EXISTS results_due ON results (next_at) WHERE done_at IS NULL;
		CREATE TABLE IF NOT EXISTS recon_forwarded (
			business_date TEXT NOT NULL, source TEXT NOT NULL, sha256 TEXT NOT NULL, file_id TEXT NOT NULL,
			forwarded_at INTEGER NOT NULL, PRIMARY KEY (business_date, source));`)
	if err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

func (s *Store) Close() error { return s.db.Close() }

// ErrReplay: this jti was accepted before.
var ErrReplay = errors.New("replayed instruction")

// Accept records jti once. It is kept until well after the instruction expires, so a copy is
// refused for as long as it could pass the expiry check.
func (s *Store) Accept(ctx context.Context, jti string, expires time.Time) error {
	_, err := s.db.ExecContext(ctx, `INSERT INTO replay (jti, expires_at, seen_at) VALUES (?, ?, ?)`,
		jti, expires.Unix(), s.Now().Unix())
	if err != nil && strings.Contains(err.Error(), "UNIQUE") {
		return ErrReplay
	}
	return err
}

// Purge forgets jtis that expired more than keep ago, and results delivered more than keep ago.
func (s *Store) Purge(ctx context.Context, keep time.Duration) error {
	cut := s.Now().Add(-keep).Unix()
	if _, err := s.db.ExecContext(ctx, `DELETE FROM replay WHERE expires_at < ?`, cut); err != nil {
		return err
	}
	_, err := s.db.ExecContext(ctx, `DELETE FROM results WHERE done_at IS NOT NULL AND done_at < ?`, cut)
	return err
}

// Result is a bank result waiting for FacePal.
type Result struct {
	ID       string
	Body     string
	Attempts int
}

// AddResult queues a result once per id; a repeat from the bank changes nothing.
func (s *Store) AddResult(ctx context.Context, id, body string) error {
	now := s.Now().Unix()
	_, err := s.db.ExecContext(ctx, `INSERT INTO results (id, body, next_at, created_at) VALUES (?, ?, ?, ?)
		ON CONFLICT (id) DO NOTHING`, id, body, now, now)
	return err
}

// DueResults returns results whose next attempt is due.
func (s *Store) DueResults(ctx context.Context, limit int) ([]Result, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id, body, attempts FROM results WHERE done_at IS NULL AND next_at <= ?
		ORDER BY created_at, id LIMIT ?`, s.Now().Unix(), limit)
	if err != nil {
		return nil, err
	}
	defer func() { _ = rows.Close() }()
	var out []Result
	for rows.Next() {
		var r Result
		if err := rows.Scan(&r.ID, &r.Body, &r.Attempts); err != nil {
			return nil, err
		}
		out = append(out, r)
	}
	return out, rows.Err()
}

// Delivered marks a result done; Retry schedules it again after wait.
func (s *Store) Delivered(ctx context.Context, id string, status int) error {
	_, err := s.db.ExecContext(ctx, `UPDATE results SET done_at = ?, last_status = ?, attempts = attempts + 1 WHERE id = ?`,
		s.Now().Unix(), status, id)
	return err
}

func (s *Store) Retry(ctx context.Context, id string, status int, wait time.Duration) error {
	_, err := s.db.ExecContext(ctx, `UPDATE results SET next_at = ?, last_status = ?, attempts = attempts + 1 WHERE id = ?`,
		s.Now().Add(wait).Unix(), status, id)
	return err
}

// Pending counts results FacePal does not have yet (for /readyz and metrics).
func (s *Store) Pending(ctx context.Context) (int, error) {
	var n int
	err := s.db.QueryRowContext(ctx, `SELECT count(*) FROM results WHERE done_at IS NULL`).Scan(&n)
	return n, err
}

// Forwarded says whether FacePal loaded the date's file from source (ADR-0035).
func (s *Store) Forwarded(ctx context.Context, date, source string) (bool, error) {
	var n int
	err := s.db.QueryRowContext(ctx, `SELECT count(*) FROM recon_forwarded WHERE business_date = ? AND source = ?`,
		date, source).Scan(&n)
	return n > 0, err
}

// MarkForwarded remembers that FacePal loaded the file; a later forward of the same date replaces it.
func (s *Store) MarkForwarded(ctx context.Context, date, source, sha, fileID string) error {
	_, err := s.db.ExecContext(ctx, `INSERT INTO recon_forwarded (business_date, source, sha256, file_id, forwarded_at)
		VALUES (?, ?, ?, ?, ?) ON CONFLICT (business_date, source) DO UPDATE SET sha256 = excluded.sha256,
		file_id = excluded.file_id, forwarded_at = excluded.forwarded_at`, date, source, sha, fileID, s.Now().Unix())
	return err
}
