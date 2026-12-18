// Package iburaq simulates iBURAQ, Palestine's instant payment system, for tests and the
// sandbox: pacs.008 in, pacs.002 out, pacs.028 inquiries, scenarios, reconciliation files.
package iburaq

import (
	"bytes"
	"context"
	"encoding/csv"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/iso20022"
	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
)

// Scenarios (X-Sim-Scenario or armed per debtor IBAN or end-to-end ID):
//
//	accept         pacs.002 ACSC after the normal delay (default)
//	reject         the merchant's bank rejects the credit: RJCT AC04 (closed account)
//	limit          over iBURAQ's transaction limit: RJCT AM02
//	reject-technical the merchant's bank timed out: RJCT AB05, which FacePal may retry (EX-02)
//	delay:<dur>    ACSC after <dur>, e.g. delay:12s (longer than FacePal's 10 s SENT timeout)
//	drop-accept    settles (ACSC) but never sends pacs.002; only pacs.028 reveals it
//	drop-reject    rejects (RJCT AC04) but never sends pacs.002
//	drop-pending   stays PDNG for ever: pacs.028 always answers PDNG (leads to EX-01)
//	recall-refuse  the merchant's bank refuses a camt.056: camt.029 RJCR CUST
//	recall-pending the merchant's bank has not answered a camt.056 yet: 202, no camt.029
var scenarios = []string{"accept", "reject", "reject-technical", "limit", "delay:", "drop-accept", "drop-reject", "drop-pending", "recall-refuse", "recall-pending"}

// Config of the simulator.
type Config struct {
	Callback    func(bic string) string // where to send pacs.002 for a debtor bank
	AnswerDelay time.Duration
	ReconDir    string
	ReconAt     string // HH:MM UTC
	Now         func() time.Time
	Log         *slog.Logger
	Client      *http.Client
}

type tx struct {
	ct        iso20022.CreditTransfer
	raw       []byte
	status    string // PDNG until final
	reason    string
	settledAt time.Time
	resent    bool // a rejected transfer sent again (EX-02); never a third time
}

// Sim is an in-memory iBURAQ: enough of the scheme to test every outcome FacePal must handle.
type Sim struct {
	cfg   Config
	book  *simkit.Book
	mu    sync.Mutex
	txs   map[string]*tx // by end-to-end ID
	wg    sync.WaitGroup
	msgID func() string
}

func NewSim(cfg Config) *Sim {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.Client == nil {
		cfg.Client = &http.Client{Timeout: 5 * time.Second}
	}
	var n int64
	var mu sync.Mutex
	return &Sim{cfg: cfg, book: simkit.NewBook(scenarios...), txs: map[string]*tx{}, msgID: func() string {
		mu.Lock()
		defer mu.Unlock()
		n++
		return fmt.Sprintf("IBRQ%s%06d", cfg.Now().UTC().Format("20060102"), n)
	}}
}

func (s *Sim) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/pacs.008", s.pacs008)
	mux.HandleFunc("POST /v1/pacs.028", s.pacs028)
	mux.HandleFunc("POST /v1/camt.056", s.camt056)
	mux.HandleFunc("GET /v1/reconciliation/{date}", s.reconciliation)
	mux.HandleFunc("POST /admin/scenarios", s.book.AdminHandler())
	mux.HandleFunc("DELETE /admin/scenarios", s.book.AdminHandler())
	mux.HandleFunc("POST /admin/reconciliation", s.writeReconNow)
	return httpkit.Chain(mux, httpkit.Trace)
}

func (s *Sim) pacs008(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", err.Error())
		return
	}
	ct, err := iso20022.ParsePacs008(body)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", err.Error())
		return
	}
	if _, err := money.Parse(ct.Amount.Value, ct.Amount.Ccy); err != nil || ct.EndToEndID == "" || ct.DebtorIBAN == "" || ct.CreditorIBAN == "" {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", "amount, end-to-end ID, debtor and creditor are required")
		return
	}
	scenario, err := s.book.Pick(r, ct.EndToEndID, ct.DebtorIBAN)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	s.mu.Lock()
	if prev, dup := s.txs[ct.EndToEndID]; dup && (bytes.Equal(prev.raw, body) || prev.status != iso20022.StatusRejected || prev.resent) {
		s.mu.Unlock()
		if bytes.Equal(prev.raw, body) {
			// The scheme's duplicate check: the same message again changes nothing.
			w.WriteHeader(http.StatusAccepted)
			return
		}
		httpkit.Problem(w, 409, "DUPLICATE_END_TO_END_ID", "a different pacs.008 already used this end-to-end ID")
		return
	}
	// A rejected transfer may be sent once more as a new message (EX-02, ADR-0047).
	resent := s.txs[ct.EndToEndID] != nil
	t := &tx{ct: ct, raw: body, status: iso20022.StatusPending, resent: resent}
	s.txs[ct.EndToEndID] = t
	s.mu.Unlock()

	status, reason, delay, send := iso20022.StatusAccepted, "", s.cfg.AnswerDelay, true
	switch {
	case scenario == "reject":
		status, reason = iso20022.StatusRejected, "AC04"
	case scenario == "reject-technical":
		status, reason = iso20022.StatusRejected, "AB05"
	case scenario == "limit":
		status, reason = iso20022.StatusRejected, "AM02"
	case strings.HasPrefix(scenario, "delay:"):
		if d, err := time.ParseDuration(strings.TrimPrefix(scenario, "delay:")); err == nil {
			delay = d
		}
	case scenario == "drop-accept":
		send = false
	case scenario == "drop-reject":
		status, reason, send = iso20022.StatusRejected, "AC04", false
	case scenario == "drop-pending":
		status, send = iso20022.StatusPending, false
	}
	s.cfg.Log.InfoContext(r.Context(), "pacs.008 received", "end_to_end_id", ct.EndToEndID, "scenario", scenario)
	w.WriteHeader(http.StatusAccepted)

	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		time.Sleep(delay)
		s.settle(ct.EndToEndID, status, reason)
		if send {
			s.sendStatus(ct)
		}
	}()
}

func (s *Sim) settle(e2e, status, reason string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t := s.txs[e2e]
	t.status, t.reason = status, reason
	if status != iso20022.StatusPending {
		t.settledAt = s.cfg.Now().UTC()
	}
}

func (s *Sim) report(e2e string) (iso20022.StatusReport, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.txs[e2e]
	if !ok {
		return iso20022.StatusReport{}, false
	}
	return iso20022.StatusReport{MsgID: s.msgID(), Created: s.cfg.Now().UTC(), EndToEndID: e2e,
		TxID: t.ct.TxID, Status: t.status, Reason: t.reason}, true
}

func (s *Sim) sendStatus(ct iso20022.CreditTransfer) {
	rep, _ := s.report(ct.EndToEndID)
	body, err := iso20022.MarshalPacs002(rep)
	if err != nil {
		s.cfg.Log.Error("marshal pacs.002", "error", err)
		return
	}
	url := s.cfg.Callback(ct.DebtorBIC)
	for attempt := 0; attempt < 3; attempt++ {
		resp, err := s.cfg.Client.Post(url, "application/xml", bytes.NewReader(body))
		if err == nil {
			resp.Body.Close()
			if resp.StatusCode < 300 {
				return
			}
		}
		time.Sleep(time.Duration(attempt+1) * 200 * time.Millisecond)
	}
	s.cfg.Log.Warn("pacs.002 not delivered", "end_to_end_id", ct.EndToEndID)
}

// pacs028 answers a status inquiry synchronously with a pacs.002.
func (s *Sim) pacs028(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	req, err := iso20022.ParsePacs028(body)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", err.Error())
		return
	}
	rep, ok := s.report(req.EndToEndID)
	if !ok {
		rep = iso20022.StatusReport{MsgID: s.msgID(), Created: s.cfg.Now().UTC(), EndToEndID: req.EndToEndID,
			TxID: req.TxID, Status: iso20022.StatusRejected, Reason: "NARR"} // unknown to the scheme
	}
	out, err := iso20022.MarshalPacs002(rep)
	if err != nil {
		httpkit.Problem(w, 500, "INTERNAL", err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/xml")
	_, _ = w.Write(out)
}

// camt056 passes a recall to the creditor's bank and answers with its camt.029 at once (ADR-0047):
// accepted unless a scenario says otherwise; an unknown or unsettled transfer is refused (NARR).
// The returned money is the debtor bank's to book; the reconciliation file is not changed.
func (s *Sim) camt056(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	req, err := iso20022.ParseCamt056(body)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", err.Error())
		return
	}
	scenario, err := s.book.Pick(r, req.EndToEndID)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	if scenario == "recall-pending" {
		w.WriteHeader(http.StatusAccepted)
		return
	}
	ans := iso20022.RecallAnswer{ID: s.msgID(), RecallID: req.ID, EndToEndID: req.EndToEndID, Status: "ACCR"}
	s.mu.Lock()
	t, ok := s.txs[req.EndToEndID]
	settled := ok && t.status == iso20022.StatusAccepted
	s.mu.Unlock()
	switch {
	case !settled:
		ans.Status, ans.Reason = "RJCR", "NARR"
	case scenario == "recall-refuse":
		ans.Status, ans.Reason = "RJCR", "CUST"
	}
	out, err := iso20022.MarshalCamt029(ans, s.cfg.Now())
	if err != nil {
		httpkit.Problem(w, 500, "INTERNAL", err.Error())
		return
	}
	w.Header().Set("Content-Type", "application/xml")
	_, _ = w.Write(out)
}

// Reconciliation file: every transaction settled on that UTC date, as CSV.
func (s *Sim) reconCSV(date string) []byte {
	s.mu.Lock()
	rows := [][]string{}
	for _, t := range s.txs {
		if !t.settledAt.IsZero() && t.settledAt.Format("2006-01-02") == date {
			rows = append(rows, []string{t.ct.EndToEndID, t.ct.TxID, t.ct.DebtorBIC, t.ct.CreditorBIC,
				t.ct.Amount.Value, t.ct.Amount.Ccy, t.status, t.reason, t.settledAt.Format(time.RFC3339)})
		}
	}
	s.mu.Unlock()
	sort.Slice(rows, func(i, j int) bool { return rows[i][0] < rows[j][0] })
	var b bytes.Buffer
	cw := csv.NewWriter(&b)
	_ = cw.Write([]string{"end_to_end_id", "tx_id", "debtor_bic", "creditor_bic", "amount", "currency", "status", "reason", "settled_at"})
	_ = cw.WriteAll(rows)
	return b.Bytes()
}

func (s *Sim) reconciliation(w http.ResponseWriter, r *http.Request) {
	date := r.PathValue("date")
	if _, err := time.Parse("2006-01-02", date); err != nil {
		httpkit.Problem(w, 400, "INVALID_DATE", "use YYYY-MM-DD")
		return
	}
	w.Header().Set("Content-Type", "text/csv")
	_, _ = w.Write(s.reconCSV(date))
}

// WriteRecon writes the file for date into ReconDir and returns its path.
func (s *Sim) WriteRecon(date string) (string, error) {
	if s.cfg.ReconDir == "" {
		return "", fmt.Errorf("RECON_DIR not set")
	}
	if err := os.MkdirAll(s.cfg.ReconDir, 0o755); err != nil {
		return "", err
	}
	path := filepath.Join(s.cfg.ReconDir, "iburaq-recon-"+date+".csv")
	return path, os.WriteFile(path, s.reconCSV(date), 0o644)
}

func (s *Sim) writeReconNow(w http.ResponseWriter, r *http.Request) {
	date := r.URL.Query().Get("date")
	if date == "" {
		date = s.cfg.Now().UTC().Format("2006-01-02")
	}
	path, err := s.WriteRecon(date)
	if err != nil {
		httpkit.Problem(w, 500, "RECON_FAILED", err.Error())
		return
	}
	httpkit.JSON(w, 200, map[string]string{"file": path})
}

// RunReconSchedule writes yesterday's file every day at ReconAt (UTC) until ctx ends.
func (s *Sim) RunReconSchedule(ctx context.Context) {
	at, err := time.Parse("15:04", s.cfg.ReconAt)
	if err != nil {
		s.cfg.Log.Error("RECON_AT must be HH:MM", "value", s.cfg.ReconAt)
		return
	}
	for {
		now := s.cfg.Now().UTC()
		next := time.Date(now.Year(), now.Month(), now.Day(), at.Hour(), at.Minute(), 0, 0, time.UTC)
		if !next.After(now) {
			next = next.Add(24 * time.Hour)
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(next.Sub(now)):
			day := next.Add(-24 * time.Hour).Format("2006-01-02")
			if path, err := s.WriteRecon(day); err != nil {
				s.cfg.Log.Error("reconciliation file", "error", err)
			} else {
				s.cfg.Log.Info("reconciliation file written", "file", path)
			}
		}
	}
}

// Wait blocks until every scheduled answer has been sent (tests).
func (s *Sim) Wait() { s.wg.Wait() }
