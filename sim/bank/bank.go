// Package bank simulates every sandbox bank at once: accounts, holds, limits, iBURAQ messages
// and results back to FacePal. Scenarios reproduce each failure in the customer journey.
package bank

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/iso20022"
	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

// Scenarios (X-Sim-Scenario, or armed per debtor IBAN or payment ID):
//
//	no-funds            refuse with AM04 whatever the balance
//	blocked             account frozen, closed or under AML review: AC06
//	daily-limit         over the bank's or iBURAQ's daily limit: AM14
//	over-facepal-limit  ask for step-up (bank app PIN) even under the limit
//	timeout             accept the connection, do nothing, never answer
//	slow:<dur>          do the work (hold, pacs.008) but answer only after <dur>
//	unavailable         503, nothing done
var scenarios = []string{"no-funds", "blocked", "daily-limit", "over-facepal-limit", "timeout", "slow:", "unavailable"}

// Instruction statuses, as reported to FacePal.
const (
	Sent         = "SENT"
	Declined     = "DECLINED"
	StepUp       = "STEP_UP_REQUIRED"
	Credited     = "CREDITED"
	Rejected     = "REJECTED"
	reasonFunds  = "AM04"
	reasonBlock  = "AC06"
	reasonDaily  = "AM14"
	reasonNoAcct = "AC01"
	reasonCcy    = "AM03"
	reasonLimit  = "FACEPAL_LIMIT"
	reasonAmount = "AM02" // a refund above what is left of the original payment
	// reasonNotRefundable: the original payment is unknown or was never credited.
	reasonNotRefundable = "NOT_REFUNDABLE"
	// Cancelled: FacePal gave up on an instruction the bank never executed (compensation).
	Cancelled = "CANCELLED"
)

// Instruction is a verified payment instruction from FacePal (the connector stub in stage L
// speaks this; the real connector arrives in stage O). The payer's account is named either by
// IBAN or, as FacePal does, by the account token the bank issued at enrolment
// (debtor_account_ref): only the bank can resolve it.
type Instruction struct {
	PaymentID        string `json:"payment_id"`
	EndToEndID       string `json:"end_to_end_id"`
	DebtorIBAN       string `json:"debtor_iban,omitempty"`
	DebtorAccountRef string `json:"debtor_account_ref,omitempty"`
	CreditorIBAN     string `json:"creditor_iban"`
	CreditorBIC      string `json:"creditor_bic"`
	CreditorName     string `json:"creditor_name"`
	Amount           string `json:"amount"`
	Currency         string `json:"currency"`
	StepUpConfirmed  bool   `json:"step_up_confirmed"`
	CallbackURL      string `json:"callback_url"`
	// OriginalEndToEndID makes this a refund: the merchant's bank sends the money back for that
	// credited payment. The bank finds both accounts itself; the account fields stay empty.
	OriginalEndToEndID string `json:"original_end_to_end_id,omitempty"`

	refuse string // set by resolveRefund: decline with this reason
	resend bool   // a rejected payment sent again (EX-02): a new pacs.008 message
}

// Result is what the bank tells FacePal, synchronously and through the callback.
type Result struct {
	PaymentID  string `json:"payment_id"`
	EndToEndID string `json:"end_to_end_id,omitempty"`
	Status     string `json:"status"`
	ReasonCode string `json:"reason_code,omitempty"`
}

type account struct {
	iban, currency, name, bank string
	balance, dailyLimit        int64 // minor units
	held                       map[string]int64
	debitedToday               int64
	day                        string
	blocked                    bool
}

type record struct {
	ins        Instruction
	key, fp    string
	first      Result // the answer given the first time; a repeat gets exactly this
	result     Result // the current state
	amount     int64
	notifyDone bool
	refunded   int64   // on a credited payment: refunds sent or credited, minor units
	refundOf   *record // on a refund: the payment it returns
	bookedAt   time.Time
	resent     bool // sent again after a reject (EX-02); never a third time
}

// Config of the bank simulator.
type Config struct {
	IburaqURL    string
	FacePalLimit int64 // per payment, minor units; above it the customer confirms with the app PIN
	Now          func() time.Time
	Log          *slog.Logger
	Client       *http.Client
}

// Bank simulates every sandbox bank at once: accounts, holds, limits, iBURAQ messages.
type Bank struct {
	cfg      Config
	book     *simkit.Book
	mu       sync.Mutex
	accounts map[string]*account
	tokens   map[string]string // account token -> IBAN
	bics     map[string]string // bank code -> BIC
	byPay    map[string]*record
	byE2E    map[string]*record
	recalls  map[string]*recallRec // by payment ID: the latest recall
	trail    map[string][]Message  // by payment ID: the ISO 20022 messages, as sent and received (TX-05)
	wg       sync.WaitGroup
}

// Message is one ISO 20022 message the bank exchanged for an instruction, byte for byte.
type Message struct {
	Type       string `json:"type"`
	Direction  string `json:"direction"` // sent or received
	Timestamp  string `json:"timestamp"`
	StatusCode string `json:"status_code,omitempty"`
	RawXML     string `json:"raw_xml"`
}

// log keeps a message of the trail and returns how to take it back.
func (b *Bank) log(paymentID, kind, direction, status string, raw []byte) (undo func()) {
	b.mu.Lock()
	defer b.mu.Unlock()
	n := len(b.trail[paymentID])
	b.trail[paymentID] = append(b.trail[paymentID], Message{Type: kind, Direction: direction,
		Timestamp: b.cfg.Now().UTC().Format("2006-01-02T15:04:05.000Z"), StatusCode: status, RawXML: string(raw)})
	return func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		if t := b.trail[paymentID]; len(t) > n {
			b.trail[paymentID] = append(t[:n:n], t[n+1:]...)
		}
	}
}

// messages is the reference orchestrator's message trail (TX-05, ADR-0075), oldest first.
func (b *Bank) messages(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	b.mu.Lock()
	_, ok := b.byPay[id]
	out := append([]Message{}, b.trail[id]...)
	b.mu.Unlock()
	if !ok {
		httpkit.Problem(w, 404, "UNKNOWN_INSTRUCTION", "")
		return
	}
	httpkit.JSON(w, 200, map[string]any{"messages": out})
}

// recallRec is a camt.056 the bank sent for a credited payment (ADR-0047).
type recallRec struct {
	key    string
	result Result // SENT until iBURAQ brings the camt.029; then ACCEPTED or REJECTED
}

// recallWindow: iBURAQ takes recalls within 3 days of the payment (BR-05).
const recallWindow = 72 * time.Hour

func NewBank(cfg Config) *Bank {
	if cfg.Now == nil {
		cfg.Now = time.Now
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.Client == nil {
		cfg.Client = &http.Client{Timeout: 5 * time.Second}
	}
	if cfg.FacePalLimit == 0 {
		cfg.FacePalLimit = 50000
	}
	return &Bank{cfg: cfg, book: simkit.NewBook(scenarios...), accounts: map[string]*account{},
		tokens: map[string]string{}, bics: map[string]string{}, byPay: map[string]*record{}, byE2E: map[string]*record{},
		recalls: map[string]*recallRec{}, trail: map[string][]Message{}}
}

// Load replaces all accounts with the seed data (customers' and merchants' accounts).
func (b *Bank) Load(d seed.Data) error {
	if err := d.Validate(); err != nil {
		return err
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	b.accounts, b.tokens, b.bics = map[string]*account{}, map[string]string{}, map[string]string{}
	for _, t := range d.Tenants {
		b.bics[t.BankCode] = t.BIC
	}
	for _, c := range d.Customers {
		for i, a := range c.Accounts {
			b.tokens[AccountToken(c.ID, i)] = a.IBAN
			bal, _ := money.Parse(a.Balance, a.Currency)
			lim, _ := money.Parse(a.DailyLimit, a.Currency)
			b.accounts[a.IBAN] = &account{iban: a.IBAN, currency: a.Currency, name: c.Name, bank: c.Bank,
				balance: bal.Minor, dailyLimit: lim.Minor, held: map[string]int64{}}
		}
	}
	for _, m := range d.Merchants {
		b.accounts[m.IBAN] = &account{iban: m.IBAN, currency: "ILS", name: m.Name, bank: m.Bank,
			dailyLimit: 1 << 62, held: map[string]int64{}}
	}
	return nil
}

// AccountToken is the token the sandbox bank issues for a customer's account at enrolment:
// acct_tok_<customer>_<n>, n counting from 1. It means nothing outside the bank.
func AccountToken(customerID string, index int) string {
	return fmt.Sprintf("acct_tok_%s_%d", customerID, index+1)
}

func (b *Bank) Routes() http.Handler {
	// FacePal-facing writes need an Idempotency-Key; iBURAQ's messages and admin calls do not.
	api := http.NewServeMux()
	api.HandleFunc("POST /v1/instructions", b.instruct)
	api.HandleFunc("GET /v1/instructions/{id}", b.getInstruction)
	api.HandleFunc("POST /v1/instructions/{id}/status-requests", b.statusRequest)
	api.HandleFunc("POST /v1/instructions/{id}/cancellations", b.cancel)
	api.HandleFunc("POST /v1/instructions/{id}/recalls", b.recall)
	api.HandleFunc("GET /v1/instructions/{id}/messages", b.messages)
	api.HandleFunc("GET /v1/accounts/{iban}", b.getAccount)
	api.HandleFunc("GET /v1/reconciliation/records/{date}", b.reconciliationRecords)
	mux := http.NewServeMux()
	mux.Handle("/v1/", httpkit.RequireIdempotencyKey(api))
	mux.HandleFunc("POST /iburaq/pacs.002", b.pacs002)
	mux.HandleFunc("POST /admin/seed", b.seed)
	mux.HandleFunc("POST /admin/scenarios", b.book.AdminHandler())
	mux.HandleFunc("DELETE /admin/scenarios", b.book.AdminHandler())
	return httpkit.Chain(mux, httpkit.Trace)
}

func (b *Bank) seed(w http.ResponseWriter, r *http.Request) {
	var d seed.Data
	if err := json.NewDecoder(io.LimitReader(r.Body, 4<<20)).Decode(&d); err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", err.Error())
		return
	}
	if err := b.Load(d); err != nil {
		httpkit.Problem(w, 422, "INVALID_SEED", err.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (b *Bank) instruct(w http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	var ins Instruction
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&ins); err != nil || ins.PaymentID == "" || ins.EndToEndID == "" {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "payment_id, end_to_end_id and the accounts are required")
		return
	}
	amt, err := money.Parse(ins.Amount, ins.Currency)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", err.Error())
		return
	}
	if ins.OriginalEndToEndID != "" {
		b.resolveRefund(&ins)
	} else if ins.DebtorIBAN == "" {
		b.mu.Lock()
		ins.DebtorIBAN = b.tokens[ins.DebtorAccountRef] // unknown tokens decline with AC01 below
		b.mu.Unlock()
	}
	scenario, err := b.book.Pick(r, ins.PaymentID, ins.DebtorIBAN)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	switch {
	case scenario == "unavailable":
		httpkit.Problem(w, 503, "BANK_UNAVAILABLE", "simulated outage")
		return
	case scenario == "timeout":
		<-r.Context().Done() // never answer, change nothing
		return
	}
	key := r.Header.Get("Idempotency-Key")
	res, status, err := b.process(r.Context(), ins, amt.Minor, key, string(raw), scenario, r.Header.Get("traceparent"))
	if err != nil {
		httpkit.Problem(w, status, err.Error(), "")
		return
	}
	if d, ok := strings.CutPrefix(scenario, "slow:"); ok {
		if dur, err := time.ParseDuration(d); err == nil {
			select {
			case <-time.After(dur):
			case <-r.Context().Done():
				return // the work is done; the caller gave up waiting and will retry with the same key
			}
		}
	}
	httpkit.JSON(w, status, res)
}

// process applies the instruction once per Idempotency-Key.
func (b *Bank) process(ctx context.Context, ins Instruction, amount int64, key, fp, scenario, traceparent string) (Result, int, error) {
	b.mu.Lock()
	if rec, ok := b.byPay[ins.PaymentID]; ok && rec.key != key && rec.result.Status == Rejected && !rec.resent {
		// EX-02 (ADR-0047): FacePal sends a rejected payment again, once, under a new key.
		delete(b.byPay, ins.PaymentID)
		delete(b.byE2E, ins.EndToEndID)
		ins.resend = true
	}
	if rec, ok := b.byPay[ins.PaymentID]; ok {
		b.mu.Unlock()
		if rec.first.Status == Cancelled {
			// FacePal cancelled it before it arrived: never execute it.
			return Result{PaymentID: ins.PaymentID, EndToEndID: ins.EndToEndID, Status: Declined, ReasonCode: Cancelled}, http.StatusOK, nil
		}
		if rec.key != key || rec.fp != fp {
			return Result{}, 409, fmt.Errorf("IDEMPOTENCY_CONFLICT")
		}
		return rec.first, statusCode(rec.first), nil
	}
	a := b.accounts[ins.DebtorIBAN]
	res := Result{PaymentID: ins.PaymentID, EndToEndID: ins.EndToEndID}
	today := b.cfg.Now().UTC().Format("2006-01-02")
	decline := func(reason string) { res.Status, res.ReasonCode = Declined, reason }
	switch {
	case ins.refuse != "":
		decline(ins.refuse)
	case ins.OriginalEndToEndID != "" && b.refundable(ins.OriginalEndToEndID) < amount:
		decline(reasonAmount)
	case a == nil:
		decline(reasonNoAcct)
	case a.currency != ins.Currency:
		decline(reasonCcy)
	case a.blocked || scenario == "blocked":
		decline(reasonBlock)
	case scenario == "no-funds" || a.balance-sum(a.held) < amount:
		decline(reasonFunds)
	case scenario == "daily-limit" || a.spentToday(today)+sum(a.held)+amount > a.dailyLimit:
		decline(reasonDaily)
	case !ins.StepUpConfirmed && (scenario == "over-facepal-limit" || amount > b.cfg.FacePalLimit):
		res.Status, res.ReasonCode = StepUp, reasonLimit
	default:
		a.held[ins.PaymentID] = amount
		res.Status = Sent
	}
	rec := &record{ins: ins, key: key, fp: fp, first: res, result: res, amount: amount, resent: ins.resend}
	if res.Status == StepUp {
		// Not recorded: the customer confirms and FacePal sends again with a new key.
		b.mu.Unlock()
		return res, statusCode(res), nil
	}
	b.byPay[ins.PaymentID] = rec
	if res.Status == Sent {
		b.byE2E[ins.EndToEndID] = rec
		if orig := b.byE2E[ins.OriginalEndToEndID]; ins.OriginalEndToEndID != "" && orig != nil {
			rec.refundOf = orig
			orig.refunded += amount
		}
	}
	debtorBIC := ""
	if len(ins.DebtorIBAN) >= 8 {
		debtorBIC = b.bics[ins.DebtorIBAN[4:8]]
	}
	debtorName := a.nameOr()
	b.mu.Unlock()

	if res.Status != Sent {
		return res, statusCode(res), nil
	}
	if err := b.sendPacs008(ctx, ins, debtorBIC, debtorName, traceparent); err != nil {
		// iBURAQ refused or is down: release the hold and report a decline; FacePal may retry.
		b.cfg.Log.Warn("pacs.008 not accepted", "payment_id", ins.PaymentID, "error", err.Error())
		b.mu.Lock()
		delete(a.held, ins.PaymentID)
		if rec.refundOf != nil {
			rec.refundOf.refunded -= amount
		}
		delete(b.byE2E, ins.EndToEndID)
		delete(b.byPay, ins.PaymentID)
		b.mu.Unlock()
		return Result{}, 502, fmt.Errorf("IBURAQ_UNAVAILABLE")
	}
	return res, statusCode(res), nil
}

// resolveRefund fills in a refund's accounts from the original payment: the merchant pays, the
// original payer receives. No customer is asked, so no step-up applies.
func (b *Bank) resolveRefund(ins *Instruction) {
	b.mu.Lock()
	defer b.mu.Unlock()
	orig, ok := b.byE2E[ins.OriginalEndToEndID]
	if !ok || orig.result.Status != Credited || orig.refundOf != nil {
		ins.refuse = reasonNotRefundable
		return
	}
	ins.DebtorIBAN, ins.CreditorIBAN = orig.ins.CreditorIBAN, orig.ins.DebtorIBAN
	if len(ins.CreditorIBAN) >= 8 {
		ins.CreditorBIC = b.bics[ins.CreditorIBAN[4:8]]
	}
	ins.CreditorName = b.accounts[ins.CreditorIBAN].nameOr()
	ins.StepUpConfirmed = true
}

// refundable is what is left of a credited payment to refund, in minor units. Caller holds mu.
func (b *Bank) refundable(originalE2E string) int64 {
	orig := b.byE2E[originalE2E]
	if orig == nil {
		return 0
	}
	return orig.amount - orig.refunded
}

func (a *account) spentToday(today string) int64 {
	if a.day != today {
		return 0
	}
	return a.debitedToday
}

func (a *account) nameOr() string {
	if a == nil {
		return ""
	}
	return a.name
}

func statusCode(r Result) int {
	if r.Status == Sent {
		return http.StatusAccepted
	}
	return http.StatusOK
}

func sum(m map[string]int64) (t int64) {
	for _, v := range m {
		t += v
	}
	return t
}

func (b *Bank) sendPacs008(ctx context.Context, ins Instruction, debtorBIC, debtorName, traceparent string) error {
	now := b.cfg.Now().UTC()
	msgID := "BK" + ins.EndToEndID
	if ins.resend {
		msgID += "R" // a new message for the same transfer
	}
	body, err := iso20022.MarshalPacs008(iso20022.CreditTransfer{
		MsgID: msgID, Created: now, EndToEndID: ins.EndToEndID, TxID: ins.PaymentID,
		Amount: iso20022.Amount{Ccy: ins.Currency, Value: ins.Amount}, DebtorName: debtorName,
		DebtorIBAN: ins.DebtorIBAN, DebtorBIC: debtorBIC, CreditorName: ins.CreditorName,
		CreditorIBAN: ins.CreditorIBAN, CreditorBIC: ins.CreditorBIC, Remittance: "FacePal " + ins.PaymentID,
	})
	if err != nil {
		return err
	}
	req, _ := http.NewRequestWithContext(context.WithoutCancel(ctx), http.MethodPost, b.cfg.IburaqURL+"/v1/pacs.008", bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/xml")
	if traceparent != "" {
		req.Header.Set("traceparent", traceparent)
	}
	undo := b.log(ins.PaymentID, "pacs.008", "sent", "", body) // before the answer can arrive
	resp, err := b.cfg.Client.Do(req)
	if err != nil {
		undo()
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusAccepted {
		undo()
		return fmt.Errorf("iBURAQ answered %d", resp.StatusCode)
	}
	return nil
}

// pacs002 is iBURAQ's answer for one of our pacs.008.
func (b *Bank) pacs002(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	rep, err := iso20022.ParsePacs002(body)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_MESSAGE", err.Error())
		return
	}
	b.mu.Lock()
	rec := b.byE2E[rep.EndToEndID]
	b.mu.Unlock()
	if rec != nil {
		b.log(rec.ins.PaymentID, "pacs.002", "received", rep.Status, body)
	}
	if res, changed := b.apply(rep); changed {
		b.notify(res)
	}
	w.WriteHeader(http.StatusOK)
}

// apply settles a final status once: ACSC debits the customer and credits the merchant,
// RJCT releases the hold. Repeats and pending statuses change nothing.
func (b *Bank) apply(rep iso20022.StatusReport) (Result, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	rec, ok := b.byE2E[rep.EndToEndID]
	if !ok || rec.result.Status != Sent || rep.Status == iso20022.StatusPending {
		if ok {
			return rec.result, false
		}
		return Result{}, false
	}
	debtor := b.accounts[rec.ins.DebtorIBAN]
	delete(debtor.held, rec.ins.PaymentID)
	rec.bookedAt = b.cfg.Now().UTC()
	switch rep.Status {
	case iso20022.StatusAccepted:
		today := b.cfg.Now().UTC().Format("2006-01-02")
		if debtor.day != today {
			debtor.day, debtor.debitedToday = today, 0
		}
		debtor.balance -= rec.amount
		debtor.debitedToday += rec.amount
		if cr := b.accounts[rec.ins.CreditorIBAN]; cr != nil {
			cr.balance += rec.amount
		}
		rec.result.Status = Credited
	default:
		rec.result.Status, rec.result.ReasonCode = Rejected, rep.Reason
		if rec.refundOf != nil {
			rec.refundOf.refunded -= rec.amount // a returned refund can be sent again
		}
	}
	return rec.result, true
}

// notify tells FacePal the final result; retried a few times, FacePal treats repeats as no-ops.
func (b *Bank) notify(res Result) {
	b.mu.Lock()
	rec := b.byPay[res.PaymentID]
	url := rec.ins.CallbackURL
	b.mu.Unlock()
	if url == "" {
		return
	}
	body, _ := json.Marshal(res)
	b.wg.Add(1)
	go func() {
		defer b.wg.Done()
		for attempt := 0; attempt < 5; attempt++ {
			req, _ := http.NewRequest(http.MethodPost, url, bytes.NewReader(body))
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("Idempotency-Key", "bank-result-"+res.PaymentID+"-"+res.Status)
			resp, err := b.cfg.Client.Do(req)
			if err == nil {
				resp.Body.Close()
				if resp.StatusCode < 300 {
					return
				}
			}
			time.Sleep(time.Duration(attempt+1) * 200 * time.Millisecond)
		}
		b.cfg.Log.Warn("result not delivered to FacePal", "payment_id", res.PaymentID)
	}()
}

// statusRequest sends a pacs.028 for a SENT instruction and applies the answer.
func (b *Bank) statusRequest(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	b.mu.Lock()
	rec, ok := b.byPay[id]
	var res Result
	if ok {
		res = rec.result
	}
	b.mu.Unlock()
	if !ok {
		httpkit.Problem(w, 404, "UNKNOWN_INSTRUCTION", "")
		return
	}
	if res.Status != Sent {
		httpkit.JSON(w, 200, res)
		return
	}
	q, _ := iso20022.MarshalPacs028(iso20022.StatusRequest{MsgID: "Q" + id, Created: b.cfg.Now().UTC(),
		EndToEndID: rec.ins.EndToEndID, TxID: id})
	b.log(id, "pacs.028", "sent", "", q)
	resp, err := b.cfg.Client.Post(b.cfg.IburaqURL+"/v1/pacs.028", "application/xml", bytes.NewReader(q))
	if err != nil {
		httpkit.Problem(w, 502, "IBURAQ_UNAVAILABLE", "")
		return
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	rep, err := iso20022.ParsePacs002(body)
	if err != nil {
		httpkit.Problem(w, 502, "IBURAQ_UNAVAILABLE", "")
		return
	}
	b.log(id, "pacs.002", "received", rep.Status, body)
	if final, changed := b.apply(rep); changed {
		res = final
	}
	httpkit.JSON(w, 200, res)
}

// recall sends a camt.056 for a credited payment through iBURAQ and books the camt.029 (RS-06,
// ADR-0047). The same key asks iBURAQ again while no answer has come, then repeats the answer. An
// accepted recall returns the whole payment to the payer; nothing is left to refund after it.
func (b *Bank) recall(w http.ResponseWriter, r *http.Request) {
	id, key := r.PathValue("id"), r.Header.Get("Idempotency-Key")
	var body struct {
		OriginalEndToEndID string `json:"original_end_to_end_id"`
		ReasonCode         string `json:"reason_code"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 1<<16)).Decode(&body); err != nil || body.ReasonCode == "" {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "original_end_to_end_id and reason_code")
		return
	}
	b.mu.Lock()
	rec, ok := b.byPay[id]
	var prior recallRec
	hasPrior := b.recalls[id] != nil
	if hasPrior {
		prior = *b.recalls[id]
	}
	var ins Instruction
	var status string
	var isRefund bool
	var bookedAt time.Time
	if ok {
		ins, status, isRefund, bookedAt = rec.ins, rec.result.Status, rec.refundOf != nil, rec.bookedAt
	}
	b.mu.Unlock()
	switch {
	case !ok:
		httpkit.Problem(w, 404, "UNKNOWN_INSTRUCTION", "")
		return
	case ins.EndToEndID != body.OriginalEndToEndID:
		httpkit.Problem(w, 400, "INVALID_REQUEST", "the recall names another transfer")
		return
	case hasPrior && prior.key == key && prior.result.Status != Sent:
		httpkit.JSON(w, 200, prior.result)
		return
	case hasPrior && prior.key != key && prior.result.Status != Rejected:
		httpkit.JSON(w, 200, Result{PaymentID: id, Status: Declined, ReasonCode: "RECALL_EXISTS"})
		return
	case status != Credited || isRefund:
		httpkit.JSON(w, 200, Result{PaymentID: id, Status: Declined, ReasonCode: "NOT_RECALLABLE"})
		return
	case b.cfg.Now().Sub(bookedAt) > recallWindow:
		httpkit.JSON(w, 200, Result{PaymentID: id, Status: Declined, ReasonCode: "RECALL_WINDOW_PASSED"})
		return
	}
	q, _ := iso20022.MarshalCamt056(iso20022.RecallRequest{ID: "R" + id, EndToEndID: ins.EndToEndID, TxID: id,
		Amount: iso20022.Amount{Ccy: ins.Currency, Value: ins.Amount}, Reason: body.ReasonCode}, b.cfg.Now())
	req, _ := http.NewRequestWithContext(r.Context(), http.MethodPost, b.cfg.IburaqURL+"/v1/camt.056", bytes.NewReader(q))
	req.Header.Set("Content-Type", "application/xml")
	if s := r.Header.Get("X-Sim-Scenario"); s != "" {
		req.Header.Set("X-Sim-Scenario", s) // for iBURAQ's side: recall-refuse, recall-pending
	}
	b.log(id, "camt.056", "sent", "", q)
	resp, err := b.cfg.Client.Do(req)
	if err != nil {
		httpkit.Problem(w, 502, "IBURAQ_UNAVAILABLE", "")
		return
	}
	defer resp.Body.Close()
	res := Result{PaymentID: id, Status: Sent}
	if resp.StatusCode != http.StatusAccepted {
		raw, _ := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
		ans, err := iso20022.ParseCamt029(raw)
		if err != nil {
			httpkit.Problem(w, 502, "IBURAQ_UNAVAILABLE", "")
			return
		}
		b.log(id, "camt.029", "received", ans.Status, raw)
		res = b.bookRecall(rec, ans)
	}
	b.mu.Lock()
	b.recalls[id] = &recallRec{key: key, result: res}
	b.mu.Unlock()
	httpkit.JSON(w, 200, res)
}

// bookRecall applies a camt.029: ACCR returns what is left of the payment to the payer.
func (b *Bank) bookRecall(rec *record, ans iso20022.RecallAnswer) Result {
	b.mu.Lock()
	defer b.mu.Unlock()
	if ans.Status != "ACCR" {
		return Result{PaymentID: rec.ins.PaymentID, Status: Rejected, ReasonCode: ans.Reason}
	}
	back := rec.amount - rec.refunded
	if cr := b.accounts[rec.ins.CreditorIBAN]; cr != nil {
		cr.balance -= back
	}
	if db := b.accounts[rec.ins.DebtorIBAN]; db != nil {
		db.balance += back
	}
	rec.refunded = rec.amount
	return Result{PaymentID: rec.ins.PaymentID, Status: "ACCEPTED"}
}

// cancel is FacePal's compensation when an instruction got no answer: if the bank never saw
// it, it is cancelled (nothing held, and a late copy is refused); otherwise the answer is the
// instruction's current status and FacePal follows the money.
func (b *Bank) cancel(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	b.mu.Lock()
	rec, ok := b.byPay[id]
	if !ok {
		rec = &record{first: Result{PaymentID: id, Status: Cancelled}, result: Result{PaymentID: id, Status: Cancelled}}
		b.byPay[id] = rec
	}
	res := rec.result
	b.mu.Unlock()
	httpkit.JSON(w, 200, res)
}

func (b *Bank) getInstruction(w http.ResponseWriter, r *http.Request) {
	b.mu.Lock()
	rec, ok := b.byPay[r.PathValue("id")]
	var res Result
	if ok {
		res = rec.result
	}
	b.mu.Unlock()
	if !ok {
		httpkit.Problem(w, 404, "UNKNOWN_INSTRUCTION", "")
		return
	}
	httpkit.JSON(w, 200, res)
}

func (b *Bank) getAccount(w http.ResponseWriter, r *http.Request) {
	b.mu.Lock()
	a, ok := b.accounts[r.PathValue("iban")]
	var out map[string]string
	if ok {
		out = map[string]string{
			"balance":  money.Money{Minor: a.balance, Currency: a.currency}.String(),
			"held":     money.Money{Minor: sum(a.held), Currency: a.currency}.String(),
			"currency": a.currency,
		}
	}
	b.mu.Unlock()
	if !ok {
		httpkit.Problem(w, 404, "UNKNOWN_ACCOUNT", "")
		return
	}
	httpkit.JSON(w, 200, out)
}

// Wait blocks until callbacks to FacePal are sent (tests).
func (b *Bank) Wait() { b.wg.Wait() }

// reconciliationRecords is the reference orchestrator's list of FacePal transfers a bank debited
// on a UTC date, BOOKED or REJECTED (ADR-0035): what the connector forwards for reconciliation.
// The simulator plays every bank, so the bank is named by its BIC. IDs, amounts and codes only.
func (b *Bank) reconciliationRecords(w http.ResponseWriter, r *http.Request) {
	date := r.PathValue("date")
	bic := r.URL.Query().Get("bic")
	if _, err := time.Parse("2006-01-02", date); err != nil || bic == "" {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "a YYYY-MM-DD date and ?bic= are required")
		return
	}
	type row struct {
		at   time.Time
		line string
	}
	var rows []row
	b.mu.Lock()
	for e2e, rec := range b.byE2E {
		if rec.bookedAt.IsZero() || rec.bookedAt.Format("2006-01-02") != date || len(rec.ins.DebtorIBAN) < 8 ||
			b.bics[rec.ins.DebtorIBAN[4:8]] != bic {
			continue
		}
		status := "BOOKED"
		if rec.result.Status == Rejected {
			status = "REJECTED"
		}
		amount := money.Money{Minor: rec.amount, Currency: rec.ins.Currency}
		rows = append(rows, row{rec.bookedAt, fmt.Sprintf("%s,%s,%s,%s,%s", e2e, amount.String(), rec.ins.Currency, status,
			rec.bookedAt.Format(time.RFC3339Nano))})
	}
	b.mu.Unlock()
	sort.Slice(rows, func(i, j int) bool { return rows[i].at.Before(rows[j].at) })
	w.Header().Set("Content-Type", "text/csv")
	var out strings.Builder
	out.WriteString("end_to_end_id,amount,currency,status,booked_at\n")
	for _, r := range rows {
		out.WriteString(r.line + "\n")
	}
	_, _ = io.WriteString(w, out.String())
}
