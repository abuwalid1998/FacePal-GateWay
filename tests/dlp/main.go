// Command dlp is the stage T data loss check (ADR-0025, 7(b)), run after the end-to-end tests
// have paid with sandbox cards: no card-like number (libs/go/dlp) in any row of any table of any
// database on the PostgreSQL server (outbox events and audit rows included), or in any service
// log. It prints where a hit is, masked, and exits 1.
//
//	dlp -db postgres://facepal@127.0.0.1:55432/postgres -logs $WORK/log -skip cards.log -expect token_service.cards
package main

import (
	"context"
	"flag"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"github.com/jackc/pgx/v5"

	"github.com/abuwalid1998/facepal-gateway/libs/go/dlp"
)

func main() {
	dbURL := flag.String("db", "", "PostgreSQL URL of any database on the server; every database is scanned")
	logs := flag.String("logs", "", "directory of log files")
	skip := flag.String("skip", "", "comma-separated log files not to scan (the card simulator plays the issuer)")
	expect := flag.String("expect", "", "comma-separated <database>.<table> that must hold rows, or the scan proves nothing")
	flag.Parse()
	ctx := context.Background()
	hits, rows, err := scanDatabases(ctx, *dbURL)
	if err != nil {
		fail(err)
	}
	for _, e := range strings.Split(*expect, ",") {
		if e != "" && rows[e] == 0 {
			fail(fmt.Errorf("%s is empty: the scan proves nothing", e))
		}
	}
	logHits, files, err := scanLogs(*logs, strings.Split(*skip, ","))
	if err != nil {
		fail(err)
	}
	hits = append(hits, logHits...)
	total := 0
	for _, n := range rows {
		total += n
	}
	fmt.Printf("dlp: %d rows in %d tables, %d log files scanned\n", total, len(rows), files)
	if len(hits) > 0 {
		for _, h := range hits {
			fmt.Println("dlp: card-like number:", h)
		}
		os.Exit(1)
	}
	fmt.Println("dlp: no card numbers")
}

func scanDatabases(ctx context.Context, raw string) (hits []string, rows map[string]int, err error) {
	rows = map[string]int{}
	conn, err := pgx.Connect(ctx, raw)
	if err != nil {
		return nil, nil, err
	}
	dbs, err := strings_(ctx, conn, "SELECT datname FROM pg_database WHERE NOT datistemplate AND datname <> 'postgres' ORDER BY 1")
	conn.Close(ctx)
	if err != nil {
		return nil, nil, err
	}
	for _, db := range dbs {
		u, _ := url.Parse(raw)
		u.Path = "/" + db
		c, err := pgx.Connect(ctx, u.String())
		if err != nil {
			return nil, nil, err
		}
		tables, err := strings_(ctx, c, `SELECT format('%I.%I', schemaname, tablename) FROM pg_tables
			WHERE schemaname NOT IN ('pg_catalog', 'information_schema') ORDER BY 1`)
		if err != nil {
			c.Close(ctx)
			return nil, nil, err
		}
		for _, table := range tables {
			values, err := strings_(ctx, c, "SELECT t::text FROM "+table+" t")
			if err != nil {
				c.Close(ctx)
				return nil, nil, fmt.Errorf("%s %s: %w", db, table, err)
			}
			rows[db+"."+strings.TrimPrefix(table, "public.")] = len(values)
			for _, v := range values {
				for _, h := range dlp.Find(v) {
					hits = append(hits, db+" "+table+": "+h)
				}
			}
		}
		c.Close(ctx)
	}
	return hits, rows, nil
}

func strings_(ctx context.Context, c *pgx.Conn, q string) ([]string, error) {
	r, err := c.Query(ctx, q)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(r, pgx.RowTo[string])
}

func scanLogs(dir string, skip []string) (hits []string, files int, err error) {
	if dir == "" {
		return nil, 0, nil
	}
	paths, err := filepath.Glob(filepath.Join(dir, "*.log"))
	if err != nil {
		return nil, 0, err
	}
	for _, p := range paths {
		if slices.Contains(skip, filepath.Base(p)) {
			continue
		}
		b, err := os.ReadFile(p)
		if err != nil {
			return nil, 0, err
		}
		files++
		for i, line := range strings.Split(string(b), "\n") {
			for _, h := range dlp.Find(line) {
				hits = append(hits, fmt.Sprintf("%s:%d: %s", filepath.Base(p), i+1, h))
			}
		}
	}
	return hits, files, nil
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "dlp:", err)
	os.Exit(2)
}
