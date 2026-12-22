// Package adaptertest is the contract every adapter passes before a bank goes live (O.1): run
// Run against the bank's orchestrator in its test environment. The REST adapter passes it
// against the bank simulator (adapter/rest).
package adaptertest

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
)

// Env is one orchestrator in a test environment.
type Env struct {
	Adapter adapter.Adapter
	// Results are what the orchestrator reports to the connector's local API.
	Results <-chan adapter.Result
	// Payer is an account token with funds for Amount; Poor one that cannot pay PoorAmount.
	Payer, Poor        string
	Amount, PoorAmount string
	Currency           string
	CreditorIBAN       string
	CreditorBIC        string
	CreditorName       string
	// ResultWithin bounds how long a sent transfer may take to be credited.
	ResultWithin time.Duration
	// PayerBIC is the payer's bank, named to an adapter with adapter.Records.
	PayerBIC string
}

// NewIDs returns a payment ID and an end-to-end ID in FacePal's formats (ADR-0016).
func NewIDs() (string, string) {
	const crockford = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
	pick := func(n int) string {
		b := make([]byte, n)
		_, _ = rand.Read(b)
		for i := range b {
			b[i] = crockford[int(b[i])%32]
		}
		return string(b)
	}
	return "pay_" + pick(26), "FPL" + time.Now().UTC().Format("20060102150405") + pick(16)
}

// Run checks the adapter's contract. The cases share one payment, in order.
func Run(t *testing.T, env Env) {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if env.ResultWithin == 0 {
		env.ResultWithin = 15 * time.Second
	}
	await := func(t *testing.T, paymentID string) adapter.Result {
		t.Helper()
		deadline := time.After(env.ResultWithin)
		for {
			select {
			case r := <-env.Results:
				if r.PaymentID == paymentID {
					return r
				}
			case <-deadline:
				t.Fatalf("no result for %s within %s", paymentID, env.ResultWithin)
			}
		}
	}
	pay, e2e := NewIDs()
	payment := adapter.Instruction{IdempotencyKey: "ins-" + pay, PaymentID: pay, EndToEndID: e2e, DebtorRef: env.Payer,
		CreditorIBAN: env.CreditorIBAN, CreditorBIC: env.CreditorBIC, CreditorName: env.CreditorName,
		Amount: env.Amount, Currency: env.Currency, StepUpConfirmed: true}

	t.Run("a payment is sent once per key and credited", func(t *testing.T) {
		first, err := env.Adapter.Instruct(ctx, payment)
		if err != nil || first.Status != "SENT" {
			t.Fatalf("instruct: %+v %v", first, err)
		}
		again, err := env.Adapter.Instruct(ctx, payment)
		if err != nil || again != first {
			t.Fatalf("the same key again: %+v %v, want %+v", again, err, first)
		}
		r := await(t, pay)
		if r.Status != "CREDITED" || r.EndToEndID != e2e {
			t.Fatalf("result %+v", r)
		}
		st, err := env.Adapter.Inquire(ctx, pay, "inq-"+pay+"-1")
		if err != nil || st.Status != "CREDITED" {
			t.Fatalf("inquiry after the credit: %+v %v", st, err)
		}
	})

	t.Run("the bank's records list the credited payment as BOOKED", func(t *testing.T) {
		rec, ok := env.Adapter.(adapter.Records)
		if !ok {
			t.Skip("this adapter does not list records (adapter.Records); reconciliation needs the bank's file another way")
		}
		body, err := rec.Records(ctx, time.Now().UTC().Format("2006-01-02"), env.PayerBIC)
		if err != nil {
			t.Fatalf("records: %v", err)
		}
		defer func() { _ = body.Close() }()
		raw, err := io.ReadAll(body)
		lines := strings.Split(strings.TrimSpace(string(raw)), "\n")
		if err != nil || lines[0] != adapter.RecordsHeader {
			t.Fatalf("records: %v, header %q", err, lines[0])
		}
		for _, l := range lines[1:] {
			f := strings.Split(l, ",")
			if len(f) == 5 && f[0] == e2e {
				if f[1] != env.Amount || f[2] != env.Currency || f[3] != "BOOKED" {
					t.Fatalf("record %q", l)
				}
				if _, err := time.Parse(time.RFC3339Nano, f[4]); err != nil {
					t.Fatalf("booked_at %q: %v", f[4], err)
				}
				return
			}
		}
		t.Fatalf("payment %s not among %d records", e2e, len(lines)-1)
	})

	t.Run("TX-05 the bank lists the payment's ISO 20022 messages", func(t *testing.T) {
		mt, ok := env.Adapter.(adapter.Messages)
		if !ok {
			t.Skip("this adapter does not list messages (adapter.Messages); the dashboard shows no message trail")
		}
		got, err := mt.Messages(ctx, pay)
		if err != nil || len(got) < 2 {
			t.Fatalf("messages: %d %v", len(got), err)
		}
		if got[0].Type != "pacs.008" || got[0].Direction != "sent" || !strings.Contains(got[0].RawXML, e2e) {
			t.Fatalf("the first message is the bank's own pacs.008, got %s %s", got[0].Type, got[0].Direction)
		}
		for _, m := range got {
			if _, err := time.Parse(time.RFC3339Nano, m.Timestamp); err != nil {
				t.Fatalf("timestamp %q: %v", m.Timestamp, err)
			}
		}
		other, _ := NewIDs()
		if _, err := mt.Messages(ctx, other); !errors.Is(err, adapter.ErrUnknownInstruction) {
			t.Fatalf("an unknown payment: %v", err)
		}
	})

	t.Run("cancelling a sent payment reports it, never undoes it", func(t *testing.T) {
		ans, err := env.Adapter.Cancel(ctx, pay, "cxl-"+pay)
		if err != nil || ans.Status == "CANCELLED" {
			t.Fatalf("cancel after the credit: %+v %v", ans, err)
		}
	})

	t.Run("a payment the bank refuses is declined with a reason", func(t *testing.T) {
		p, e := NewIDs()
		ans, err := env.Adapter.Instruct(ctx, adapter.Instruction{IdempotencyKey: "ins-" + p, PaymentID: p, EndToEndID: e,
			DebtorRef: env.Poor, CreditorIBAN: env.CreditorIBAN, CreditorBIC: env.CreditorBIC, CreditorName: env.CreditorName,
			Amount: env.PoorAmount, Currency: env.Currency, StepUpConfirmed: true})
		if err != nil || ans.Status != "DECLINED" || ans.ReasonCode == "" {
			t.Fatalf("instruct: %+v %v", ans, err)
		}
	})

	t.Run("an unknown payment is reported unknown; cancelling it stops a late copy", func(t *testing.T) {
		p, e := NewIDs()
		if _, err := env.Adapter.Inquire(ctx, p, "inq-"+p+"-1"); !errors.Is(err, adapter.ErrUnknownInstruction) {
			t.Fatalf("inquiry: %v, want ErrUnknownInstruction", err)
		}
		ans, err := env.Adapter.Cancel(ctx, p, "cxl-"+p)
		if err != nil || ans.Status != "CANCELLED" {
			t.Fatalf("cancel: %+v %v", ans, err)
		}
		late, err := env.Adapter.Instruct(ctx, adapter.Instruction{IdempotencyKey: "ins-" + p, PaymentID: p, EndToEndID: e,
			DebtorRef: env.Payer, CreditorIBAN: env.CreditorIBAN, CreditorBIC: env.CreditorBIC, CreditorName: env.CreditorName,
			Amount: env.Amount, Currency: env.Currency, StepUpConfirmed: true})
		if err != nil || late.Status != "DECLINED" {
			t.Fatalf("a late copy of a cancelled instruction: %+v %v", late, err)
		}
	})

	t.Run("a refund returns a credited payment once", func(t *testing.T) {
		refund := func(n int) (adapter.Answer, string, error) {
			rf, e := NewIDs()
			rf = "rf_" + rf[4:]
			ans, err := env.Adapter.Instruct(ctx, adapter.Instruction{IdempotencyKey: fmt.Sprintf("rfi-%s-%d", rf, n),
				PaymentID: rf, EndToEndID: e, Amount: env.Amount, Currency: env.Currency, OriginalEndToEndID: e2e})
			return ans, rf, err
		}
		ans, rf, err := refund(1)
		if err != nil || ans.Status != "SENT" {
			t.Fatalf("refund: %+v %v", ans, err)
		}
		if r := await(t, rf); r.Status != "CREDITED" {
			t.Fatalf("refund result %+v", r)
		}
		if ans, _, err := refund(2); err != nil || ans.Status != "DECLINED" {
			t.Fatalf("a second full refund: %+v %v", ans, err)
		}
	})

	t.Run("a recall of a credited payment is answered once per key", func(t *testing.T) {
		rc, ok := env.Adapter.(adapter.Recaller)
		if !ok {
			t.Skip("this adapter cannot recall (adapter.Recaller); the connector declines recalls with NARR")
		}
		p, e := NewIDs()
		in := payment
		in.IdempotencyKey, in.PaymentID, in.EndToEndID = "ins-"+p, p, e
		if ans, err := env.Adapter.Instruct(ctx, in); err != nil || ans.Status != "SENT" {
			t.Fatalf("instruct: %+v %v", ans, err)
		}
		if r := await(t, p); r.Status != "CREDITED" {
			t.Fatalf("result %+v", r)
		}
		// FacePal asks again with the same key until the answer is final.
		var ans adapter.Answer
		var err error
		for i := 0; i < 50; i++ {
			if ans, err = rc.Recall(ctx, p, e, "DUPL", "rcl-"+p+"-1"); err != nil || ans.Status != "SENT" {
				break
			}
			time.Sleep(100 * time.Millisecond)
		}
		if err != nil || ans.Status != "ACCEPTED" {
			t.Fatalf("recall: %+v %v", ans, err)
		}
		if again, err := rc.Recall(ctx, p, e, "DUPL", "rcl-"+p+"-1"); err != nil || again != ans {
			t.Fatalf("the same key again: %+v %v", again, err)
		}
		if other, err := rc.Recall(ctx, p, e, "DUPL", "rcl-"+p+"-2"); err != nil || other.Status != "DECLINED" {
			t.Fatalf("a second recall of returned money: %+v %v", other, err)
		}
		if _, err := rc.Recall(ctx, p, e2e, "DUPL", "rcl-"+p+"-3"); !errors.Is(err, adapter.ErrRefused) {
			t.Fatalf("a recall naming another transfer: %v", err)
		}
	})
}
