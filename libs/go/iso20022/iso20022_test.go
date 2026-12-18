package iso20022

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func sample(t *testing.T, name string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "..", "..", "contracts", "iso20022", "samples", name))
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestSamplesParse(t *testing.T) {
	ct, err := ParsePacs008(sample(t, "pacs.008.xml"))
	if err != nil || ct.EndToEndID != "FPL20261209174206A7" || ct.Amount.Value != "87.50" || ct.Amount.Ccy != "ILS" {
		t.Fatalf("pacs.008: %+v %v", ct, err)
	}
	ok, err := ParsePacs002(sample(t, "pacs.002.accepted.xml"))
	if err != nil || ok.Status != StatusAccepted {
		t.Fatalf("pacs.002 accepted: %+v %v", ok, err)
	}
	rj, err := ParsePacs002(sample(t, "pacs.002.rejected.xml"))
	if err != nil || rj.Status != StatusRejected || rj.Reason != "AC04" {
		t.Fatalf("pacs.002 rejected: %+v %v", rj, err)
	}
	if q, err := ParsePacs028(sample(t, "pacs.028.xml")); err != nil || q.EndToEndID != ct.EndToEndID {
		t.Fatalf("pacs.028: %+v %v", q, err)
	}
	if r, err := ParseCamt056(sample(t, "camt.056.xml")); err != nil || r.Reason != "DUPL" || r.Amount.Value != "87.50" {
		t.Fatalf("camt.056: %+v %v", r, err)
	}
	if a, err := ParseCamt029(sample(t, "camt.029.xml")); err != nil || a.Status != "ACCR" {
		t.Fatalf("camt.029: %+v %v", a, err)
	}
}

func TestRoundTrip(t *testing.T) {
	now := time.Date(2026, 12, 9, 17, 42, 6, 0, time.UTC)
	in := CreditTransfer{MsgID: "m1", Created: now, EndToEndID: "FPL20261209174206A7", TxID: "pay_x",
		Amount: Amount{Ccy: "ILS", Value: "87.50"}, DebtorBIC: "BANKAPSXXXX", CreditorBIC: "BANKBPSXXXX", Remittance: "FACEPAL o m/t"}
	b, err := MarshalPacs008(in)
	if err != nil {
		t.Fatal(err)
	}
	out, err := ParsePacs008(b)
	if err != nil || out != in {
		t.Fatalf("round trip:\n%+v\n%+v\n%v", in, out, err)
	}
	r := StatusReport{MsgID: "s1", Created: now, EndToEndID: in.EndToEndID, TxID: "pay_x", Status: StatusRejected, Reason: "AM04"}
	b, _ = MarshalPacs002(r)
	if got, err := ParsePacs002(b); err != nil || got != r {
		t.Fatalf("pacs.002 round trip: %+v %v", got, err)
	}
}

func TestWrongNamespaceRefused(t *testing.T) {
	if _, err := ParsePacs002(sample(t, "pacs.008.xml")); err == nil {
		t.Fatal("pacs.008 accepted as pacs.002")
	}
}

func FuzzParsePacs002(f *testing.F) {
	f.Add(string(sampleBytes("pacs.002.accepted.xml")))
	f.Fuzz(func(t *testing.T, s string) { _, _ = ParsePacs002([]byte(s)) })
}

func sampleBytes(name string) []byte {
	b, _ := os.ReadFile(filepath.Join("..", "..", "..", "contracts", "iso20022", "samples", name))
	return b
}

func TestRS06Camt029CarriesTheRefusalReason(t *testing.T) {
	in := RecallAnswer{ID: "A1", RecallID: "RCL1", EndToEndID: "FPL1", Status: "RJCR", Reason: "CUST"}
	b, err := MarshalCamt029(in, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	out, err := ParseCamt029(b)
	if err != nil || out != in {
		t.Fatalf("round trip: %+v %v", out, err)
	}
}
