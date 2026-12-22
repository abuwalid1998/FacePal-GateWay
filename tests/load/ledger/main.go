// Command ledger is the load tests' proof that no payment was lost or doubled (stage W,
// ADR-0051). After k6 stops it waits for every payment and refund made since -since to end, then
// compares the engine's rows, the bank simulator's balances of the load payers and the merchant,
// and what k6 counted (Check). It prints the result as JSON and exits 1 on any problem.
//
//	ledger balance -bank http://127.0.0.1:8091 -iban PS87SBKA000000000000000900001
//	ledger check -root . -db postgres://facepal@127.0.0.1:55432/transaction_engine -bank http://127.0.0.1:8091 \
//	  -first 1 -customers 1200 -merchant-iban PS87... -merchant-before 1234.00 -since 2026-12-18T10:00:00Z -k6 summary.json
//	ledger sink -addr 127.0.0.1:18990   (answers merchant webhooks 204, for the online scenario)
//	ledger arm -iburaq http://127.0.0.1:8092 -first 1 -customers 900 -every 10 -scenario drop-accept
//	ledger live -dashboard http://127.0.0.1:8096 -signin http://127.0.0.1:8095 -for 2m   (delay of the live monitor's events)
//
// It reads amounts and statuses only: no account references, customer data or tokens.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"net/http"
	"os"
	"time"

	"github.com/jackc/pgx/v5"

	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

func main() {
	if len(os.Args) < 2 {
		fail(fmt.Errorf("usage: ledger balance|check|sink|arm|live [flags]"))
	}
	switch os.Args[1] {
	case "balance":
		fs := flag.NewFlagSet("balance", flag.ExitOnError)
		bank := fs.String("bank", "http://127.0.0.1:8091", "bank simulator URL")
		iban := fs.String("iban", "", "account")
		_ = fs.Parse(os.Args[2:])
		a, err := account(*bank, *iban)
		if err != nil {
			fail(err)
		}
		fmt.Println(a.Balance)
	case "sink":
		fs := flag.NewFlagSet("sink", flag.ExitOnError)
		addr := fs.String("addr", "127.0.0.1:18990", "listen address")
		_ = fs.Parse(os.Args[2:])
		srv := &http.Server{Addr: *addr, ReadHeaderTimeout: 5 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
			w.WriteHeader(http.StatusNoContent)
		})}
		fail(srv.ListenAndServe())
	case "check":
		check(os.Args[2:])
	case "arm":
		arm(os.Args[2:])
	case "live":
		live(os.Args[2:])
	default:
		fail(fmt.Errorf("unknown command %q", os.Args[1]))
	}
}

func check(args []string) {
	fs := flag.NewFlagSet("check", flag.ExitOnError)
	root := fs.String("root", ".", "repository root (tenants/ and sim/seed/data/)")
	db := fs.String("db", "", "the transaction engine's database URL")
	bank := fs.String("bank", "http://127.0.0.1:8091", "bank simulator URL")
	first := fs.Int("first", 1, "the first load customer of the run (cus_load_<first>)")
	customers := fs.Int("customers", 0, "how many load customers the run may have used, from -first")
	payerBank := fs.String("payer-bank", "sbkb", "LOAD_BANK given to the bank simulator")
	merchantIBAN := fs.String("merchant-iban", "", "the merchant's account")
	merchantBefore := fs.String("merchant-before", "", "the merchant's balance before the run")
	since := fs.String("since", "", "RFC 3339 time the run started")
	k6 := fs.String("k6", "", "k6 --summary-export file")
	grace := fs.Duration("grace", 2*time.Minute, "how long to wait for payments still in flight")
	out := fs.String("out", "", "write the result here as well")
	_ = fs.Parse(args)
	start, err := time.Parse(time.RFC3339, *since)
	if err != nil {
		fail(fmt.Errorf("-since: %w", err))
	}
	ctx := context.Background()
	conn, err := pgx.Connect(ctx, *db)
	if err != nil {
		fail(err)
	}
	defer func() { _ = conn.Close(ctx) }()

	var s Snapshot
	deadline := time.Now().Add(*grace)
	for {
		if s.Payments, s.Refunds, err = rows(ctx, conn, start); err != nil {
			fail(err)
		}
		if settled(s) || time.Now().After(deadline) {
			break
		}
		time.Sleep(2 * time.Second)
	}
	if s.Unknowns, err = unknowns(ctx, conn, start); err != nil {
		fail(err)
	}
	if s.K6Approved, s.K6Refunds, err = k6Counts(*k6); err != nil {
		fail(err)
	}
	if s.PayerDebit, s.PayerHeld, err = payers(*root, *bank, *payerBank, *first, *customers); err != nil {
		fail(err)
	}
	m, err := account(*bank, *merchantIBAN)
	if err != nil {
		fail(err)
	}
	if s.MerchantGain, err = diff(m.Balance, *merchantBefore); err != nil {
		fail(err)
	}
	r, err := Check(s)
	if err != nil {
		fail(err)
	}
	raw, _ := json.MarshalIndent(r, "", "  ")
	fmt.Println(string(raw))
	if *out != "" {
		if err := os.WriteFile(*out, append(raw, '\n'), 0o644); err != nil {
			fail(err)
		}
	}
	if len(r.Problems) > 0 {
		os.Exit(1)
	}
}

func rows(ctx context.Context, conn *pgx.Conn, since time.Time) ([]Payment, []Refund, error) {
	var ps []Payment
	r, err := conn.Query(ctx, `SELECT id, status, amount, currency FROM payments WHERE created_at >= $1`, since)
	if err != nil {
		return nil, nil, err
	}
	for r.Next() {
		var p Payment
		if err := r.Scan(&p.ID, &p.Status, &p.Amount, &p.Currency); err != nil {
			return nil, nil, err
		}
		ps = append(ps, p)
	}
	if err := r.Err(); err != nil {
		return nil, nil, err
	}
	var fs []Refund
	r, err = conn.Query(ctx, `SELECT payment_id, status, amount, currency FROM refunds WHERE created_at >= $1`, since)
	if err != nil {
		return nil, nil, err
	}
	for r.Next() {
		var f Refund
		if err := r.Scan(&f.PaymentID, &f.Status, &f.Amount, &f.Currency); err != nil {
			return nil, nil, err
		}
		fs = append(fs, f)
	}
	return ps, fs, r.Err()
}

// unknowns reads, for each payment of the run that went UNKNOWN, when it first did and when it
// first left UNKNOWN (the engine's audit trail).
func unknowns(ctx context.Context, conn *pgx.Conn, since time.Time) ([]Unknown, error) {
	r, err := conn.Query(ctx, `
		SELECT min(t.at) FILTER (WHERE t.to_status = 'UNKNOWN'),
		       min(t.at) FILTER (WHERE t.from_status = 'UNKNOWN' AND t.to_status <> 'UNKNOWN')
		FROM payment_transitions t JOIN payments p ON p.id = t.payment_id
		WHERE p.created_at >= $1
		GROUP BY t.payment_id
		HAVING bool_or(t.to_status = 'UNKNOWN')`, since)
	if err != nil {
		return nil, err
	}
	var us []Unknown
	for r.Next() {
		var entered time.Time
		var left *time.Time
		if err := r.Scan(&entered, &left); err != nil {
			return nil, err
		}
		u := Unknown{Entered: entered}
		if left != nil {
			u.Left = *left
		}
		us = append(us, u)
	}
	return us, r.Err()
}

func settled(s Snapshot) bool {
	for _, p := range s.Payments {
		if inFlight[p.Status] {
			return false
		}
	}
	for _, f := range s.Refunds {
		if f.Status == "PENDING" || f.Status == "SENT" {
			return false
		}
	}
	return true
}

func k6Counts(path string) (approved, refunds int, err error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return 0, 0, err
	}
	var sum struct {
		Metrics map[string]struct {
			Count float64 `json:"count"`
		} `json:"metrics"`
	}
	if err := json.Unmarshal(raw, &sum); err != nil {
		return 0, 0, fmt.Errorf("%s: %w", path, err)
	}
	return int(sum.Metrics["payments_approved"].Count), int(sum.Metrics["refunds_accepted"].Count), nil
}

type acct struct {
	Balance string `json:"balance"`
	Held    string `json:"held"`
}

func account(bank, iban string) (acct, error) {
	var a acct
	resp, err := http.Get(bank + "/v1/accounts/" + iban)
	if err != nil {
		return a, err
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return a, fmt.Errorf("account: %s", resp.Status) // the IBAN is not printed
	}
	return a, json.NewDecoder(resp.Body).Decode(&a)
}

// payers adds up, over the run's load customers, opening balance less balance now, and holds.
// A warm-up run uses other customers, so its payments do not count here.
func payers(root, bank, tenant string, first, n int) (debit, held string, err error) {
	d, err := seed.Load(root)
	if err != nil {
		return "", "", err
	}
	if first < 1 || n < 0 {
		return "", "", fmt.Errorf("-first from 1 and -customers from 0")
	}
	pop, err := d.LoadPopulation(tenant, first-1+n)
	if err != nil {
		return "", "", err
	}
	pop = pop[first-1:]
	var dm, hm int64
	for _, c := range pop {
		a, err := account(bank, c.Accounts[0].IBAN)
		if err != nil {
			return "", "", err
		}
		open, _ := money.Parse(c.Accounts[0].Balance, "ILS")
		now, err := money.Parse(a.Balance, "ILS")
		if err != nil {
			return "", "", err
		}
		h, err := money.Parse(a.Held, "ILS")
		if err != nil {
			return "", "", err
		}
		dm += open.Minor - now.Minor
		hm += h.Minor
	}
	return money.Money{Minor: dm}.String(), money.Money{Minor: hm}.String(), nil
}

func diff(after, before string) (string, error) {
	a, err := money.Parse(after, "ILS")
	if err != nil {
		return "", err
	}
	b, err := money.Parse(before, "ILS")
	if err != nil {
		return "", err
	}
	return money.Money{Minor: a.Minor - b.Minor}.String(), nil
}

func fail(err error) {
	fmt.Fprintln(os.Stderr, "ledger:", err)
	os.Exit(1)
}
