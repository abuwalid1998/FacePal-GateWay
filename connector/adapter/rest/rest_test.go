package rest_test

import (
	"encoding/json"
	"errors"
	"math/big"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/connector/adapter"
	"github.com/abuwalid1998/facepal-gateway/connector/adapter/adaptertest"
	"github.com/abuwalid1998/facepal-gateway/connector/adapter/rest"
	"github.com/abuwalid1998/facepal-gateway/sim/bank"
	"github.com/abuwalid1998/facepal-gateway/sim/iburaq"
	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

// The REST adapter passes the adapter contract against the bank and iBURAQ simulators (O.1).
func TestTheRESTAdapterPassesTheContractAgainstTheBankSimulator(t *testing.T) {
	results := make(chan adapter.Result, 32)
	local := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var res adapter.Result
		if json.NewDecoder(r.Body).Decode(&res) != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		results <- res
		w.WriteHeader(http.StatusAccepted)
	}))
	defer local.Close()

	var bankSrv *httptest.Server
	ib := iburaq.NewSim(iburaq.Config{Callback: func(string) string { return bankSrv.URL + "/iburaq/pacs.002" }, AnswerDelay: 20 * time.Millisecond})
	ibSrv := httptest.NewServer(ib.Routes())
	defer ibSrv.Close()
	b := bank.NewBank(bank.Config{IburaqURL: ibSrv.URL, FacePalLimit: 1 << 40})
	bankSrv = httptest.NewServer(b.Routes())
	defer bankSrv.Close()
	d, err := seed.Load("../../..")
	if err != nil {
		t.Fatal(err)
	}
	if err := b.Load(d); err != nil {
		t.Fatal(err)
	}

	// The richest and the poorest ILS account of the seed data, and a merchant of the payer's bank.
	var payer, poor string
	var payerBank string
	var most, least *big.Rat
	for _, c := range d.Customers {
		for i, a := range c.Accounts {
			bal, ok := new(big.Rat).SetString(a.Balance)
			if !ok || a.Currency != "ILS" {
				continue
			}
			if most == nil || bal.Cmp(most) > 0 {
				most, payer, payerBank = bal, bank.AccountToken(c.ID, i), c.Bank
			}
			if least == nil || bal.Cmp(least) < 0 {
				least, poor = bal, bank.AccountToken(c.ID, i)
			}
		}
	}
	var creditor seed.Merchant
	for _, m := range d.Merchants {
		if m.Bank != payerBank {
			creditor = m
		}
	}
	bic := map[string]string{}
	for _, tn := range d.Tenants {
		bic[tn.ID] = tn.BIC
	}
	poorAmount := new(big.Rat).Add(least, big.NewRat(1, 1))

	adaptertest.Run(t, adaptertest.Env{
		Adapter: rest.New(bankSrv.URL, local.URL+"/local/v1/results"),
		Results: results,
		Payer:   payer, Poor: poor,
		Amount: "12.50", PoorAmount: poorAmount.FloatString(2), Currency: "ILS",
		CreditorIBAN: creditor.IBAN, CreditorBIC: bic[creditor.Bank], CreditorName: creditor.Name,
		PayerBIC: bic[payerBank],
	})
}

func TestTheRESTAdapterTellsUnavailableFromRefused(t *testing.T) {
	status := 503
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Idempotency-Key") != "k" || r.Header.Get("traceparent") != "00-abc-def-01" {
			w.WriteHeader(http.StatusTeapot)
			return
		}
		w.WriteHeader(status)
	}))
	defer srv.Close()
	a := rest.New(srv.URL, "http://local/results")
	ctx := rest.WithTraceparent(t.Context(), "00-abc-def-01")
	for code, want := range map[int]error{503: adapter.ErrUnavailable, 429: adapter.ErrUnavailable, 404: adapter.ErrUnknownInstruction, 400: adapter.ErrRefused} {
		status = code
		if _, err := a.Inquire(ctx, "pay_1", "k"); !isErr(err, want) {
			t.Errorf("%d: %v, want %v", code, err, want)
		}
	}
	srv.Close()
	if _, err := a.Inquire(ctx, "pay_1", "k"); !isErr(err, adapter.ErrUnavailable) {
		t.Errorf("no answer: %v", err)
	}
}

func isErr(err, want error) bool { return errors.Is(err, want) }
