package iburaq

import (
	"bytes"
	"encoding/csv"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/iso20022"
)

type bankStub struct {
	mu      sync.Mutex
	reports []iso20022.StatusReport
}

func (b *bankStub) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	rep, err := iso20022.ParsePacs002(body)
	if err != nil {
		w.WriteHeader(400)
		return
	}
	b.mu.Lock()
	b.reports = append(b.reports, rep)
	b.mu.Unlock()
}

func (b *bankStub) got() []iso20022.StatusReport {
	b.mu.Lock()
	defer b.mu.Unlock()
	return append([]iso20022.StatusReport(nil), b.reports...)
}

func setup(t *testing.T) (*Sim, *httptest.Server, *bankStub) {
	t.Helper()
	bank := &bankStub{}
	bs := httptest.NewServer(bank)
	t.Cleanup(bs.Close)
	sim := NewSim(Config{Callback: func(string) string { return bs.URL }, AnswerDelay: 10 * time.Millisecond, ReconDir: t.TempDir()})
	srv := httptest.NewServer(sim.Routes())
	t.Cleanup(srv.Close)
	return sim, srv, bank
}

var seq int

func transfer(t *testing.T) (iso20022.CreditTransfer, []byte) {
	t.Helper()
	seq++
	ct := iso20022.CreditTransfer{
		MsgID: "MSG" + time.Now().Format("150405.000000"), Created: time.Now().UTC(),
		EndToEndID: "FPL20261209120000" + string(rune('A'+seq%26)) + string(rune('A'+(seq/26)%26)),
		TxID:       "TX1", Amount: iso20022.Amount{Ccy: "ILS", Value: "87.50"},
		DebtorName: "Test Customer 001", DebtorIBAN: "PS35SBKA000000000000000000001", DebtorBIC: "SBKAPS22",
		CreditorName: "Sandbox Corner Grocery Ramallah", CreditorIBAN: "PS87SBKA000000000000000900001", CreditorBIC: "SBKAPS22",
	}
	b, err := iso20022.MarshalPacs008(ct)
	if err != nil {
		t.Fatal(err)
	}
	return ct, b
}

func post(t *testing.T, url string, body []byte, scenario string) *http.Response {
	t.Helper()
	req, _ := http.NewRequest("POST", url, bytes.NewReader(body))
	req.Header.Set("Content-Type", "application/xml")
	if scenario != "" {
		req.Header.Set("X-Sim-Scenario", scenario)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	return resp
}

func inquire(t *testing.T, srv *httptest.Server, e2e string) iso20022.StatusReport {
	t.Helper()
	q, _ := iso20022.MarshalPacs028(iso20022.StatusRequest{MsgID: "Q1", Created: time.Now().UTC(), EndToEndID: e2e, TxID: "TX1"})
	resp := post(t, srv.URL+"/v1/pacs.028", q, "")
	body, _ := io.ReadAll(resp.Body)
	rep, err := iso20022.ParsePacs002(body)
	if err != nil {
		t.Fatalf("pacs.028 answer: %v %s", err, body)
	}
	return rep
}

func TestOutcomes(t *testing.T) {
	cases := []struct {
		scenario       string
		callback       bool
		status, reason string
	}{
		{"", true, "ACSC", ""},
		{"accept", true, "ACSC", ""},
		{"reject", true, "RJCT", "AC04"},
		{"limit", true, "RJCT", "AM02"},
		{"delay:50ms", true, "ACSC", ""},
		{"drop-accept", false, "ACSC", ""},
		{"drop-reject", false, "RJCT", "AC04"},
		{"drop-pending", false, "PDNG", ""},
	}
	for _, c := range cases {
		t.Run("scenario="+c.scenario, func(t *testing.T) {
			sim, srv, bank := setup(t)
			ct, body := transfer(t)
			if resp := post(t, srv.URL+"/v1/pacs.008", body, c.scenario); resp.StatusCode != 202 {
				t.Fatalf("status %d", resp.StatusCode)
			}
			sim.Wait()
			got := bank.got()
			if c.callback {
				if len(got) != 1 || got[0].Status != c.status || got[0].Reason != c.reason || got[0].EndToEndID != ct.EndToEndID {
					t.Fatalf("pacs.002 %+v", got)
				}
			} else if len(got) != 0 {
				t.Fatalf("pacs.002 sent for a dropped answer: %+v", got)
			}
			if rep := inquire(t, srv, ct.EndToEndID); rep.Status != c.status || rep.Reason != c.reason {
				t.Fatalf("pacs.028 answer %+v", rep)
			}
		})
	}
}

func TestStatusIsPendingUntilTheAnswer(t *testing.T) {
	sim, srv, _ := setup(t)
	ct, body := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body, "delay:300ms")
	if rep := inquire(t, srv, ct.EndToEndID); rep.Status != "PDNG" {
		t.Fatalf("before the answer: %+v", rep)
	}
	sim.Wait()
	if rep := inquire(t, srv, ct.EndToEndID); rep.Status != "ACSC" {
		t.Fatalf("after the answer: %+v", rep)
	}
}

func TestDuplicates(t *testing.T) {
	sim, srv, bank := setup(t)
	ct, body := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body, "")
	if resp := post(t, srv.URL+"/v1/pacs.008", body, ""); resp.StatusCode != 202 {
		t.Fatalf("identical resend: %d", resp.StatusCode)
	}
	changed := bytes.Replace(body, []byte("87.50"), []byte("88.50"), 1)
	if resp := post(t, srv.URL+"/v1/pacs.008", changed, ""); resp.StatusCode != 409 {
		t.Fatalf("different message with the same end-to-end ID: %d", resp.StatusCode)
	}
	sim.Wait()
	if n := len(bank.got()); n != 1 {
		t.Fatalf("%d answers for one transfer", n)
	}
	_ = ct
}

func TestArmedScenarioByDebtorIBAN(t *testing.T) {
	sim, srv, bank := setup(t)
	req, _ := http.NewRequest("POST", srv.URL+"/admin/scenarios", strings.NewReader(`{"key":"PS35SBKA000000000000000000001","scenario":"reject","times":1}`))
	if resp, _ := http.DefaultClient.Do(req); resp.StatusCode != 204 {
		t.Fatalf("arm: %d", resp.StatusCode)
	}
	_, body := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body, "")
	_, body2 := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body2, "")
	sim.Wait()
	got := bank.got()
	statuses := map[string]int{}
	for _, r := range got {
		statuses[r.Status]++
	}
	if statuses["RJCT"] != 1 || statuses["ACSC"] != 1 {
		t.Fatalf("armed once, want one reject then normal: %+v", got)
	}
}

func TestUnknownScenarioIsRefused(t *testing.T) {
	_, srv, _ := setup(t)
	_, body := transfer(t)
	if resp := post(t, srv.URL+"/v1/pacs.008", body, "explode"); resp.StatusCode != 400 {
		t.Fatalf("status %d", resp.StatusCode)
	}
}

func TestReconciliationFile(t *testing.T) {
	sim, srv, _ := setup(t)
	ct, body := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body, "")
	_, pending := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", pending, "drop-pending")
	sim.Wait()
	path, err := sim.WriteRecon(time.Now().UTC().Format("2006-01-02"))
	if err != nil {
		t.Fatal(err)
	}
	f, _ := os.Open(path)
	rows, err := csv.NewReader(f).ReadAll()
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 2 || rows[1][0] != ct.EndToEndID || rows[1][4] != "87.50" || rows[1][6] != "ACSC" {
		t.Fatalf("file %v: want the header and only the settled transfer", rows)
	}
}

func TestReconciliationScheduleRunsAtTheConfiguredTime(t *testing.T) {
	dir := t.TempDir()
	// Clock 1 second before 00:00 UTC; the schedule must write the file for the previous day.
	now := time.Date(2026, 12, 9, 23, 59, 59, 0, time.UTC)
	var mu sync.Mutex
	clock := func() time.Time { mu.Lock(); defer mu.Unlock(); return now }
	sim := NewSim(Config{Callback: func(string) string { return "http://127.0.0.1:1" }, ReconDir: dir, ReconAt: "00:00", Now: clock})
	ctx, cancel := contextWithTimeout(3 * time.Second)
	defer cancel()
	go sim.RunReconSchedule(ctx)
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if _, err := os.Stat(dir + "/iburaq-recon-2026-12-09.csv"); err == nil {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatal("no reconciliation file at 00:00")
}

// recall sends a camt.056 for a transfer and reads the camt.029, or nil when none came yet.
func recall(t *testing.T, srv *httptest.Server, e2e, scenario string) *iso20022.RecallAnswer {
	t.Helper()
	q, _ := iso20022.MarshalCamt056(iso20022.RecallRequest{ID: "RCL1", EndToEndID: e2e, TxID: "TX1",
		Amount: iso20022.Amount{Ccy: "ILS", Value: "87.50"}, Reason: "DUPL"}, time.Now())
	resp := post(t, srv.URL+"/v1/camt.056", q, scenario)
	defer resp.Body.Close()
	if resp.StatusCode == http.StatusAccepted {
		return nil
	}
	body, _ := io.ReadAll(resp.Body)
	a, err := iso20022.ParseCamt029(body)
	if err != nil {
		t.Fatalf("camt.029 %d: %v", resp.StatusCode, err)
	}
	return &a
}

// RS-06: the creditor's bank answers a recall of a settled transfer with a camt.029 through
// iBURAQ: accepted by default, refused (CUST) or no answer yet as armed; an unknown or unsettled
// transfer is refused (NARR).
func TestRS06RecallIsAnsweredWithCamt029(t *testing.T) {
	sim, srv, _ := setup(t)
	ct, b := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", b, "").Body.Close()
	sim.Wait()
	if a := recall(t, srv, ct.EndToEndID, ""); a == nil || a.Status != "ACCR" || a.RecallID != "RCL1" || a.EndToEndID != ct.EndToEndID {
		t.Fatalf("accepted recall: %+v", a)
	}
	if a := recall(t, srv, ct.EndToEndID, "recall-refuse"); a == nil || a.Status != "RJCR" || a.Reason != "CUST" {
		t.Fatalf("refused recall: %+v", a)
	}
	if a := recall(t, srv, ct.EndToEndID, "recall-pending"); a != nil {
		t.Fatalf("pending recall answered: %+v", a)
	}
	if a := recall(t, srv, "FPLUNKNOWN", ""); a == nil || a.Status != "RJCR" || a.Reason != "NARR" {
		t.Fatalf("unknown transfer: %+v", a)
	}
}

// EX-02 (ADR-0047): a technically rejected transfer may be sent again under the same end-to-end
// ID as a new message; an identical resend is still the duplicate it was, and an accepted one
// cannot be sent again.
func TestEX02ARejectedTransferMayBeSentAgain(t *testing.T) {
	sim, srv, bank := setup(t)
	ct, body := transfer(t)
	post(t, srv.URL+"/v1/pacs.008", body, "reject-technical")
	sim.Wait()
	if got := bank.got(); len(got) != 1 || got[0].Status != "RJCT" || got[0].Reason != "AB05" {
		t.Fatalf("a technical reject: %+v", got)
	}
	if resp := post(t, srv.URL+"/v1/pacs.008", body, ""); resp.StatusCode != 202 {
		t.Fatalf("identical resend: %d", resp.StatusCode)
	}
	sim.Wait()
	if n := len(bank.got()); n != 1 {
		t.Fatalf("an identical resend was answered again: %d answers", n)
	}
	ct.MsgID = "MSGRETRY" + ct.MsgID[3:]
	again, _ := iso20022.MarshalPacs008(ct)
	if resp := post(t, srv.URL+"/v1/pacs.008", again, ""); resp.StatusCode != 202 {
		t.Fatalf("the retry: %d", resp.StatusCode)
	}
	sim.Wait()
	if got := bank.got(); len(got) != 2 || got[1].Status != "ACSC" {
		t.Fatalf("the retry's answer: %+v", got)
	}
	ct.MsgID = "MSGTHIRD" + ct.MsgID[8:]
	third, _ := iso20022.MarshalPacs008(ct)
	if resp := post(t, srv.URL+"/v1/pacs.008", third, ""); resp.StatusCode != 409 {
		t.Fatalf("an accepted transfer sent again: %d", resp.StatusCode)
	}
}
