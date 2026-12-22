package bank

import (
	"bytes"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/iso20022"
	"github.com/abuwalid1998/facepal-gateway/sim/iburaq"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

// world: the bank simulator, a real iBURAQ simulator and a fake FacePal receiving results.
type world struct {
	t       *testing.T
	bank    *Bank
	ib      *iburaq.Sim
	bankURL string
	ibURL   string
	data    seed.Data
	mu      sync.Mutex
	results []Result
	fpURL   string
}

func newWorld(t *testing.T) *world {
	t.Helper()
	w := &world{t: t}
	fp := httptest.NewServer(http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		var res Result
		_ = json.NewDecoder(r.Body).Decode(&res)
		w.mu.Lock()
		w.results = append(w.results, res)
		w.mu.Unlock()
	}))
	t.Cleanup(fp.Close)
	w.fpURL = fp.URL

	var bankSrv *httptest.Server
	w.ib = iburaq.NewSim(iburaq.Config{Callback: func(string) string { return bankSrv.URL + "/iburaq/pacs.002" }, AnswerDelay: 20 * time.Millisecond})
	ibSrv := httptest.NewServer(w.ib.Routes())
	t.Cleanup(ibSrv.Close)
	w.ibURL = ibSrv.URL

	w.bank = NewBank(Config{IburaqURL: ibSrv.URL, FacePalLimit: 50000})
	bankSrv = httptest.NewServer(w.bank.Routes())
	t.Cleanup(bankSrv.Close)
	w.bankURL = bankSrv.URL

	d, err := seed.Load("../..")
	if err != nil {
		t.Fatal(err)
	}
	w.data = d
	if err := w.bank.Load(d); err != nil {
		t.Fatal(err)
	}
	return w
}

// customer returns the first account matching the predicate.
func (w *world) customer(pred func(seed.Account) bool) seed.Account {
	for _, c := range w.data.Customers {
		for _, a := range c.Accounts {
			if pred(a) {
				return a
			}
		}
	}
	w.t.Fatal("no seed customer matches")
	return seed.Account{}
}

var n int

func (w *world) instruction(debtor seed.Account, amount string) Instruction {
	n++
	m := w.data.Merchants[0]
	id := "pay_01JF8Q2K9D4X7M5N3P2R6S8T" + string(rune('A'+n%20)) + string(rune('A'+(n/20)%20))
	return Instruction{PaymentID: id, EndToEndID: "FPL20261209120000" + id[len(id)-2:], DebtorIBAN: debtor.IBAN,
		CreditorIBAN: m.IBAN, CreditorBIC: "SBKAPS22", CreditorName: m.Name, Amount: amount, Currency: "ILS", CallbackURL: w.fpURL}
}

func (w *world) send(ins Instruction, key, scenario string, timeout time.Duration) (int, Result, error) {
	body, _ := json.Marshal(ins)
	req, _ := http.NewRequest("POST", w.bankURL+"/v1/instructions", bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", key)
	if scenario != "" {
		req.Header.Set("X-Sim-Scenario", scenario)
	}
	resp, err := (&http.Client{Timeout: timeout}).Do(req)
	if err != nil {
		return 0, Result{}, err
	}
	defer resp.Body.Close()
	var res Result
	_ = json.NewDecoder(resp.Body).Decode(&res)
	return resp.StatusCode, res, nil
}

func (w *world) account(iban string) (balance, held string) {
	resp, err := http.Get(w.bankURL + "/v1/accounts/" + iban)
	if err != nil {
		w.t.Fatal(err)
	}
	var a map[string]string
	_ = json.NewDecoder(resp.Body).Decode(&a)
	return a["balance"], a["held"]
}

func (w *world) settle() {
	w.ib.Wait()
	w.bank.Wait()
}

func (w *world) callbacks() []Result {
	w.mu.Lock()
	defer w.mu.Unlock()
	return append([]Result(nil), w.results...)
}

func (w *world) statusRequest(id string) Result {
	req, _ := http.NewRequest("POST", w.bankURL+"/v1/instructions/"+id+"/status-requests", nil)
	req.Header.Set("Idempotency-Key", "sr-"+time.Now().Format("150405.000000000"))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer resp.Body.Close()
	var res Result
	_ = json.NewDecoder(resp.Body).Decode(&res)
	return res
}

func rich(a seed.Account) bool { return a.Balance == "5000.00" && a.DailyLimit == "2000.00" }

func TestHappyPathCreditsTheMerchantOnce(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	merchant := w.data.Merchants[0].IBAN
	ins := w.instruction(debtor, "87.50")
	code, res, err := w.send(ins, "k1", "", 2*time.Second)
	if err != nil || code != 202 || res.Status != Sent {
		t.Fatalf("%d %+v %v", code, res, err)
	}
	w.settle()
	if cb := w.callbacks(); len(cb) != 1 || cb[0].Status != Credited || cb[0].PaymentID != ins.PaymentID {
		t.Fatalf("callbacks %+v", cb)
	}
	if bal, held := w.account(debtor.IBAN); bal != "4912.50" || held != "0.00" {
		t.Fatalf("debtor %s held %s", bal, held)
	}
	if bal, _ := w.account(merchant); bal != "87.50" {
		t.Fatalf("merchant %s", bal)
	}
}

func TestDeclines(t *testing.T) {
	cases := []struct {
		name, scenario, amount, reason string
		debtor                         func(seed.Account) bool
	}{
		{"no funds (empty account)", "", "10.00", "AM04", func(a seed.Account) bool { return a.Balance == "0.00" }},
		{"no funds (scenario)", "no-funds", "10.00", "AM04", rich},
		{"over the daily limit (account limit 100.00)", "", "150.00", "AM14", func(a seed.Account) bool {
			return a.DailyLimit == "100.00" && a.Balance == "5000.00" || a.DailyLimit == "100.00" && a.Balance == "1200.00"
		}},
		{"over the daily limit (scenario)", "daily-limit", "10.00", "AM14", rich},
		{"account frozen or under AML review", "blocked", "10.00", "AC06", rich},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			w := newWorld(t)
			debtor := w.customer(c.debtor)
			before, _ := w.account(debtor.IBAN)
			code, res, _ := w.send(w.instruction(debtor, c.amount), "k", c.scenario, 2*time.Second)
			if code != 200 || res.Status != Declined || res.ReasonCode != c.reason {
				t.Fatalf("%d %+v", code, res)
			}
			w.settle()
			if after, held := w.account(debtor.IBAN); after != before || held != "0.00" {
				t.Fatalf("money moved: %s -> %s, held %s", before, after, held)
			}
			if len(w.callbacks()) != 0 {
				t.Fatal("a declined instruction produced a callback")
			}
		})
	}
}

func TestOverTheFacePalLimitNeedsStepUp(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "600.00")
	if code, res, _ := w.send(ins, "k1", "", 2*time.Second); code != 200 || res.Status != StepUp {
		t.Fatalf("%d %+v", code, res)
	}
	if _, held := w.account(debtor.IBAN); held != "0.00" {
		t.Fatal("hold placed before step-up")
	}
	ins.StepUpConfirmed = true
	if code, res, _ := w.send(ins, "k2", "", 2*time.Second); code != 202 || res.Status != Sent {
		t.Fatalf("after step-up: %d %+v", code, res)
	}
	w.settle()
	if bal, _ := w.account(debtor.IBAN); bal != "4400.00" {
		t.Fatalf("balance %s", bal)
	}
}

func TestBankTimeoutChangesNothingAndTheRetrySucceeds(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "20.00")
	if _, _, err := w.send(ins, "k1", "timeout", 300*time.Millisecond); err == nil {
		t.Fatal("expected a client timeout")
	}
	if _, held := w.account(debtor.IBAN); held != "0.00" {
		t.Fatal("timeout placed a hold")
	}
	if code, res, _ := w.send(ins, "k1", "", 2*time.Second); code != 202 || res.Status != Sent {
		t.Fatalf("retry: %d %+v", code, res)
	}
	w.settle()
	if bal, _ := w.account(debtor.IBAN); bal != "4980.00" {
		t.Fatalf("balance %s", bal)
	}
}

func TestSlowAnswerThenRetryWithTheSameKeyChargesOnce(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "30.00")
	if _, _, err := w.send(ins, "k1", "slow:2s", 300*time.Millisecond); err == nil {
		t.Fatal("expected a client timeout")
	}
	code, res, _ := w.send(ins, "k1", "", 2*time.Second)
	if code != 202 || res.Status != Sent {
		t.Fatalf("retry: %d %+v", code, res)
	}
	time.Sleep(100 * time.Millisecond)
	w.settle()
	if bal, held := w.account(debtor.IBAN); bal != "4970.00" || held != "0.00" {
		t.Fatalf("charged more than once: balance %s held %s", bal, held)
	}
	if cb := w.callbacks(); len(cb) != 1 {
		t.Fatalf("%d results for one payment", len(cb))
	}
}

func TestDuplicateInstruction(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "10.00")
	_, first, _ := w.send(ins, "k1", "", 2*time.Second)
	_, again, _ := w.send(ins, "k1", "", 2*time.Second)
	if first != again {
		t.Fatalf("repeat returned a different result: %+v vs %+v", first, again)
	}
	changed := ins
	changed.Amount = "11.00"
	if code, _, _ := w.send(changed, "k1", "", 2*time.Second); code != 409 {
		t.Fatalf("same payment, different body: %d", code)
	}
	w.settle()
	if bal, _ := w.account(debtor.IBAN); bal != "4990.00" {
		t.Fatalf("balance %s", bal)
	}
}

func arm(t *testing.T, url, key, scenario string) {
	t.Helper()
	resp, err := http.Post(url+"/admin/scenarios", "application/json",
		strings.NewReader(`{"key":"`+key+`","scenario":"`+scenario+`","times":1}`))
	if err != nil || resp.StatusCode != 204 {
		b, _ := io.ReadAll(resp.Body)
		t.Fatalf("arm %s: %v %s", scenario, err, b)
	}
}

func TestMerchantsBankRejectsTheCreditAndTheHoldIsReleased(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	arm(t, w.ibURL, debtor.IBAN, "reject")
	ins := w.instruction(debtor, "40.00")
	if _, res, _ := w.send(ins, "k1", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("%+v", res)
	}
	w.settle()
	if cb := w.callbacks(); len(cb) != 1 || cb[0].Status != Rejected || cb[0].ReasonCode != "AC04" {
		t.Fatalf("callbacks %+v", cb)
	}
	if bal, held := w.account(debtor.IBAN); bal != "5000.00" || held != "0.00" {
		t.Fatalf("balance %s held %s", bal, held)
	}
}

func TestStatusUnknownIsResolvedByPacs028(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	arm(t, w.ibURL, debtor.IBAN, "drop-accept")
	ins := w.instruction(debtor, "50.00")
	w.send(ins, "k1", "", 2*time.Second)
	w.settle()
	if len(w.callbacks()) != 0 {
		t.Fatal("no pacs.002 means no result yet")
	}
	if _, held := w.account(debtor.IBAN); held != "50.00" {
		t.Fatalf("hold %s", held)
	}
	if res := w.statusRequest(ins.PaymentID); res.Status != Credited {
		t.Fatalf("pacs.028: %+v", res)
	}
	if res := w.statusRequest(ins.PaymentID); res.Status != Credited {
		t.Fatalf("repeat pacs.028: %+v", res)
	}
	if bal, held := w.account(debtor.IBAN); bal != "4950.00" || held != "0.00" {
		t.Fatalf("balance %s held %s", bal, held)
	}
}

func TestStatusStaysUnknownWhileIburaqIsPending(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	arm(t, w.ibURL, debtor.IBAN, "drop-pending")
	ins := w.instruction(debtor, "50.00")
	w.send(ins, "k1", "", 2*time.Second)
	w.settle()
	if res := w.statusRequest(ins.PaymentID); res.Status != Sent {
		t.Fatalf("pacs.028 while pending: %+v", res)
	}
	if _, held := w.account(debtor.IBAN); held != "50.00" {
		t.Fatalf("hold must stay until the outcome is known: %s", held)
	}
}

func TestBankOrIburaqUnavailable(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	if code, _, _ := w.send(w.instruction(debtor, "10.00"), "k1", "unavailable", 2*time.Second); code != 503 {
		t.Fatalf("bank outage: %d", code)
	}
	w.bank.cfg.IburaqURL = "http://127.0.0.1:1"
	if code, _, _ := w.send(w.instruction(debtor, "10.00"), "k2", "", 2*time.Second); code != 502 {
		t.Fatalf("iBURAQ down: %d", code)
	}
	if _, held := w.account(debtor.IBAN); held != "0.00" {
		t.Fatalf("hold left behind: %s", held)
	}
}

func TestWritesNeedAnIdempotencyKey(t *testing.T) {
	w := newWorld(t)
	body, _ := json.Marshal(w.instruction(w.customer(rich), "1.00"))
	resp, _ := http.Post(w.bankURL+"/v1/instructions", "application/json", bytes.NewReader(body))
	if resp.StatusCode != 400 {
		t.Fatalf("status %d", resp.StatusCode)
	}
}

func (w *world) post(path, key string) Result {
	req, _ := http.NewRequest("POST", w.bankURL+path, nil)
	req.Header.Set("Idempotency-Key", key)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer resp.Body.Close()
	var res Result
	_ = json.NewDecoder(resp.Body).Decode(&res)
	return res
}

func TestTheAccountTokenNamesTheAccount(t *testing.T) {
	w := newWorld(t)
	var c seed.Customer
	for _, x := range w.data.Customers {
		if len(x.Accounts) > 0 && rich(x.Accounts[0]) {
			c = x
			break
		}
	}
	if c.ID == "" {
		t.Fatal("no rich customer")
	}
	ins := w.instruction(c.Accounts[0], "25.00")
	ins.DebtorIBAN, ins.DebtorAccountRef = "", AccountToken(c.ID, 0)
	if code, res, _ := w.send(ins, "k1", "", 2*time.Second); code != 202 || res.Status != Sent {
		t.Fatalf("%d %+v", code, res)
	}
	w.settle()
	if bal, _ := w.account(c.Accounts[0].IBAN); bal != "4975.00" {
		t.Fatalf("balance %s", bal)
	}
	other := w.instruction(c.Accounts[0], "25.00")
	other.DebtorIBAN, other.DebtorAccountRef = "", "acct_tok_nobody_1"
	if code, res, _ := w.send(other, "k2", "", 2*time.Second); code != 200 || res.Status != Declined || res.ReasonCode != reasonNoAcct {
		t.Fatalf("unknown token: %d %+v", code, res)
	}
}

func TestCancellingBeforeTheInstructionArrivesStopsIt(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "30.00")
	if res := w.post("/v1/instructions/"+ins.PaymentID+"/cancellations", "c1"); res.Status != Cancelled {
		t.Fatalf("%+v", res)
	}
	// The instruction FacePal gave up on arrives late: refused, nothing held.
	if code, res, _ := w.send(ins, "k1", "", 2*time.Second); code != 200 || res.Status != Declined || res.ReasonCode != Cancelled {
		t.Fatalf("late instruction: %d %+v", code, res)
	}
	if bal, held := w.account(debtor.IBAN); bal != "5000.00" || held != "0.00" {
		t.Fatalf("money moved: %s %s", bal, held)
	}
}

func TestCancellingAfterSendingReportsTheMoney(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "30.00")
	if code, _, _ := w.send(ins, "k1", "", 2*time.Second); code != 202 {
		t.Fatal(code)
	}
	w.settle()
	if res := w.post("/v1/instructions/"+ins.PaymentID+"/cancellations", "c1"); res.Status != Credited {
		t.Fatalf("%+v", res)
	}
}

// refund is the merchant's bank returning money for a credited payment: it names the original
// end-to-end ID and the bank finds both accounts itself.
func (w *world) refund(original Instruction, id, amount string) Instruction {
	return Instruction{PaymentID: id, EndToEndID: "FPL20261209130000" + id[len(id)-2:], OriginalEndToEndID: original.EndToEndID,
		Amount: amount, Currency: "ILS", CallbackURL: w.fpURL}
}

func TestRefundsReturnTheMoneyThroughIburaqUpToTheOriginalAmount(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	merchant := w.data.Merchants[0].IBAN
	ins := w.instruction(debtor, "87.50")
	if code, _, err := w.send(ins, "pay", "", 2*time.Second); err != nil || code != 202 {
		t.Fatalf("payment %d %v", code, err)
	}
	w.settle()

	first := w.refund(ins, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAA", "30.00")
	code, res, err := w.send(first, "rf-1", "", 2*time.Second)
	if err != nil || code != 202 || res.Status != Sent {
		t.Fatalf("refund %d %+v %v", code, res, err)
	}
	w.settle()
	if bal, _ := w.account(debtor.IBAN); bal != "4942.50" {
		t.Fatalf("payer after refund %s, want 4942.50", bal)
	}
	if bal, held := w.account(merchant); bal != "57.50" || held != "0.00" {
		t.Fatalf("merchant after refund %s held %s", bal, held)
	}
	cb := w.callbacks()
	if last := cb[len(cb)-1]; last.PaymentID != first.PaymentID || last.Status != Credited {
		t.Fatalf("refund result %+v", last)
	}

	// The same refund again: the first answer, no second debit.
	if _, again, _ := w.send(first, "rf-1", "", 2*time.Second); again.Status != Sent {
		t.Fatalf("repeat %+v", again)
	}
	over := w.refund(ins, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAB", "57.51")
	if _, res, _ := w.send(over, "rf-2", "", 2*time.Second); res.Status != Declined || res.ReasonCode != reasonAmount {
		t.Fatalf("over-refund %+v", res)
	}
	rest := w.refund(ins, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAC", "57.50")
	if _, res, _ := w.send(rest, "rf-3", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("rest %+v", res)
	}
	w.settle()
	if bal, _ := w.account(debtor.IBAN); bal != "5000.00" {
		t.Fatalf("payer after full refund %s", bal)
	}
}

func TestOnlyACreditedPaymentCanBeRefunded(t *testing.T) {
	w := newWorld(t)
	unknown := Instruction{EndToEndID: "FPL20261209120000NOPE"}
	if _, res, _ := w.send(w.refund(unknown, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAD", "1.00"), "rf-x", "", 2*time.Second); res.Status != Declined ||
		res.ReasonCode != reasonNotRefundable {
		t.Fatalf("unknown original %+v", res)
	}
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "10.00")
	arm(t, w.ibURL, debtor.IBAN, "reject")
	if _, _, err := w.send(ins, "pay-rj", "", 2*time.Second); err != nil {
		t.Fatal(err)
	}
	w.settle()
	if _, res, _ := w.send(w.refund(ins, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAE", "1.00"), "rf-y", "", 2*time.Second); res.Status != Declined ||
		res.ReasonCode != reasonNotRefundable {
		t.Fatalf("rejected original %+v", res)
	}
}

func TestReconciliationRecordsListWhatTheBankDebited(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	bic := ""
	for _, tn := range w.data.Tenants {
		if tn.BankCode == debtor.IBAN[4:8] {
			bic = tn.BIC
		}
	}
	paid := w.instruction(debtor, "87.50")
	if _, res, _ := w.send(paid, "k1", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("%+v", res)
	}
	w.settle()
	arm(t, w.ibURL, debtor.IBAN, "reject")
	returned := w.instruction(debtor, "40.00")
	if _, res, _ := w.send(returned, "k2", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("%+v", res)
	}
	w.settle()
	declined := w.instruction(debtor, "999999.00") // never sent: not a record
	_, _, _ = w.send(declined, "k3", "", 2*time.Second)

	get := func(path string) (int, string) {
		resp, err := http.Get(w.bankURL + path)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		return resp.StatusCode, string(b)
	}
	today := time.Now().UTC().Format("2006-01-02")
	code, body := get("/v1/reconciliation/records/" + today + "?bic=" + bic)
	lines := strings.Split(strings.TrimSpace(body), "\n")
	if code != 200 || len(lines) != 3 || lines[0] != "end_to_end_id,amount,currency,status,booked_at" {
		t.Fatalf("%d %q", code, body)
	}
	want := map[string]string{paid.EndToEndID: "87.50,ILS,BOOKED", returned.EndToEndID: "40.00,ILS,REJECTED"}
	for _, l := range lines[1:] {
		f := strings.Split(l, ",")
		if len(f) != 5 || want[f[0]] != strings.Join(f[1:4], ",") || !strings.HasPrefix(f[4], today+"T") {
			t.Fatalf("record %q", l)
		}
		delete(want, f[0])
	}
	if code, body := get("/v1/reconciliation/records/" + today + "?bic=NOTMYBIC"); code != 200 || strings.Count(body, "\n") != 1 {
		t.Fatalf("another bank's records: %d %q", code, body)
	}
	if code, _ := get("/v1/reconciliation/records/" + today); code != 400 {
		t.Fatalf("without a BIC: %d", code)
	}
	if code, _ := get("/v1/reconciliation/records/12-09-2026?bic=" + bic); code != 400 {
		t.Fatalf("bad date: %d", code)
	}
}

func (w *world) recall(paymentID, e2e, key, scenario string) (int, Result) {
	body, _ := json.Marshal(map[string]string{"original_end_to_end_id": e2e, "reason_code": "DUPL"})
	req, _ := http.NewRequest("POST", w.bankURL+"/v1/instructions/"+paymentID+"/recalls", bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", key)
	if scenario != "" {
		req.Header.Set("X-Sim-Scenario", scenario)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		w.t.Fatal(err)
	}
	defer resp.Body.Close()
	var res Result
	_ = json.NewDecoder(resp.Body).Decode(&res)
	return resp.StatusCode, res
}

// RS-06 (ADR-0047): the payer's bank sends camt.056 through iBURAQ; when the merchant's bank
// accepts, the money comes back. Asking again with the same key gives the same answer and moves
// nothing twice.
func TestRS06AnAcceptedRecallReturnsTheMoneyOnce(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	merchant := w.data.Merchants[0].IBAN
	ins := w.instruction(debtor, "87.50")
	if code, _, err := w.send(ins, "pay", "", 2*time.Second); err != nil || code != 202 {
		t.Fatalf("payment %d %v", code, err)
	}
	w.settle()
	if code, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-1", ""); code != 200 || res.Status != "ACCEPTED" {
		t.Fatalf("recall %d %+v", code, res)
	}
	if _, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-1", ""); res.Status != "ACCEPTED" {
		t.Fatalf("repeat %+v", res)
	}
	if bal, _ := w.account(debtor.IBAN); bal != "5000.00" {
		t.Fatalf("payer after recall %s", bal)
	}
	if bal, _ := w.account(merchant); bal != "0.00" {
		t.Fatalf("merchant after recall %s", bal)
	}
	// Nothing is left to refund or recall.
	if _, res, _ := w.send(w.refund(ins, "rf_01JF8Q2K9D4X7M5N3P2R6S8TAD", "0.01"), "rf-after", "", 2*time.Second); res.Status != Declined {
		t.Fatalf("refund after recall %+v", res)
	}
	if _, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-2", ""); res.Status != Declined || res.ReasonCode != "RECALL_EXISTS" {
		t.Fatalf("second recall %+v", res)
	}
}

// RS-06: a refused recall moves nothing and may be followed by another; an unanswered one stays
// SENT until iBURAQ has the answer; a recall needs a credited payment within 3 days and must name
// the payment's own transfer.
func TestRS06RecallRefusalsAndTheWindow(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	ins := w.instruction(debtor, "10.00")
	w.send(ins, "pay", "", 2*time.Second)
	w.settle()
	if _, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-1", "recall-refuse"); res.Status != Rejected || res.ReasonCode != "CUST" {
		t.Fatalf("refused %+v", res)
	}
	if bal, _ := w.account(debtor.IBAN); bal != "4990.00" {
		t.Fatalf("payer after refusal %s", bal)
	}
	if _, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-2", "recall-pending"); res.Status != Sent {
		t.Fatalf("pending %+v", res)
	}
	if _, res := w.recall(ins.PaymentID, ins.EndToEndID, "rcl-2", ""); res.Status != "ACCEPTED" {
		t.Fatalf("answered later %+v", res)
	}
	if code, _ := w.recall(ins.PaymentID, "FPLOTHER", "rcl-3", ""); code != 400 {
		t.Fatalf("another transfer: %d", code)
	}
	if code, _ := w.recall("pay_01JF8Q2K9D4X7M5N3P2R6S8TZZ", "FPLOTHER", "rcl-4", ""); code != 404 {
		t.Fatalf("unknown payment: %d", code)
	}

	late := w.instruction(debtor, "5.00")
	w.send(late, "pay-late", "", 2*time.Second)
	w.settle()
	w.bank.cfg.Now = func() time.Time { return time.Now().Add(73 * time.Hour) }
	if _, res := w.recall(late.PaymentID, late.EndToEndID, "rcl-5", ""); res.Status != Declined || res.ReasonCode != "RECALL_WINDOW_PASSED" {
		t.Fatalf("late %+v", res)
	}
}

// EX-02 (ADR-0047): FacePal sends a technically rejected payment again, once, under a new key and
// the same end-to-end ID; the money moves once.
func TestEX02ARejectedPaymentIsSentAgainOnceUnderANewKey(t *testing.T) {
	w := newWorld(t)
	debtor := w.customer(rich)
	arm(t, w.ibURL, debtor.IBAN, "reject-technical")
	ins := w.instruction(debtor, "40.00")
	if _, res, _ := w.send(ins, "ins-1", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("%+v", res)
	}
	w.settle()
	if cb := w.callbacks(); len(cb) != 1 || cb[0].Status != Rejected || cb[0].ReasonCode != "AB05" {
		t.Fatalf("callbacks %+v", cb)
	}
	if _, res, _ := w.send(ins, "ins-1", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("the same key repeats the first answer: %+v", res)
	}
	if _, res, _ := w.send(ins, "ins-1-r1", "", 2*time.Second); res.Status != Sent {
		t.Fatalf("the retry: %+v", res)
	}
	w.settle()
	if cb := w.callbacks(); len(cb) != 2 || cb[1].Status != Credited || cb[1].EndToEndID != ins.EndToEndID {
		t.Fatalf("callbacks %+v", cb)
	}
	if bal, held := w.account(debtor.IBAN); bal != "4960.00" || held != "0.00" {
		t.Fatalf("balance %s held %s", bal, held)
	}
	if code, _, _ := w.send(ins, "ins-1-r2", "", 2*time.Second); code != 409 {
		t.Fatalf("a credited payment sent again under another key: %d", code)
	}
}

// TX-05 (ADR-0075): the bank lists every ISO 20022 message of a payment, byte for byte as it was
// exchanged, oldest first.
func TestTX05TheMessageTrailIsWhatTheBankSentAndReceived(t *testing.T) {
	w := newWorld(t)
	trail := func(id string) (int, []Message) {
		resp, err := http.Get(w.bankURL + "/v1/instructions/" + id + "/messages")
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		var out struct {
			Messages []Message `json:"messages"`
		}
		_ = json.NewDecoder(resp.Body).Decode(&out)
		return resp.StatusCode, out.Messages
	}
	if code, _ := trail("pay_01JF8Q2K9D4X7M5N3P2R6S8TZZ"); code != 404 {
		t.Fatalf("an unknown payment: %d", code)
	}
	ins := w.instruction(w.customer(rich), "87.50")
	if code, _, err := w.send(ins, "pay", "", 2*time.Second); err != nil || code != 202 {
		t.Fatalf("payment %d %v", code, err)
	}
	w.settle()
	w.recall(ins.PaymentID, ins.EndToEndID, "rcl-1", "")
	_, got := trail(ins.PaymentID)
	var kinds []string
	for _, m := range got {
		kinds = append(kinds, m.Type+" "+m.Direction+" "+m.StatusCode)
	}
	want := "pacs.008 sent |pacs.002 received ACSC|camt.056 sent |camt.029 received ACCR"
	if strings.Join(kinds, "|") != want {
		t.Fatalf("trail %q, want %q", strings.Join(kinds, "|"), want)
	}
	ct, err := iso20022.ParsePacs008([]byte(got[0].RawXML))
	if err != nil || ct.EndToEndID != ins.EndToEndID || ct.Amount.Value != "87.50" {
		t.Fatalf("raw pacs.008 %+v %v", ct, err)
	}
	if _, err := iso20022.ParseCamt029([]byte(got[3].RawXML)); err != nil {
		t.Fatalf("raw camt.029: %v", err)
	}
}
