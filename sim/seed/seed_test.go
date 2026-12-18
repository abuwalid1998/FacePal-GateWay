package seed

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func repoRoot(t *testing.T) string {
	t.Helper()
	root, err := filepath.Abs("../..")
	if err != nil {
		t.Fatal(err)
	}
	return root
}

func TestTheCommittedSeedDataIsValid(t *testing.T) {
	d, err := Load(repoRoot(t))
	if err != nil {
		t.Fatal(err)
	}
	if err := d.Validate(); err != nil {
		t.Fatal(err)
	}
	if len(d.Tenants) < 2 || len(d.Merchants) < 2 || len(d.Customers) < 10 {
		t.Fatalf("too little seed data: %d tenants, %d merchants, %d customers",
			len(d.Tenants), len(d.Merchants), len(d.Customers))
	}
}

func TestSeedDataCoversTheFailureScenarios(t *testing.T) {
	d, _ := Load(repoRoot(t))
	var empty, lowLimit bool
	for _, c := range d.Customers {
		for _, a := range c.Accounts {
			empty = empty || a.Balance == "0.00"
			lowLimit = lowLimit || a.DailyLimit == "100.00"
		}
	}
	if !empty || !lowLimit {
		t.Fatalf("need a customer with no funds (%v) and one with a low limit (%v)", empty, lowLimit)
	}
}

func TestIBANChecksum(t *testing.T) {
	if !ValidIBAN("PS35SBKA000000000000000000001") {
		t.Fatal("valid IBAN refused")
	}
	for _, bad := range []string{"PS36SBKA000000000000000000001", "PS35SBKA00000000000000000001", "GB35SBKA000000000000000000001", ""} {
		if ValidIBAN(bad) {
			t.Fatalf("%q accepted", bad)
		}
	}
}

func TestValidateRefusesBadData(t *testing.T) {
	cases := map[string]func(*Data){
		"tenant not synthetic":  func(d *Data) { d.Tenants[0].Synthetic = false },
		"unknown merchant bank": func(d *Data) { d.Merchants[0].Bank = "nobank" },
		"bad merchant iban":     func(d *Data) { d.Merchants[0].IBAN = "PS00SBKA000000000000000900001" },
		"iban at another bank":  func(d *Data) { d.Customers[0].Accounts[0].IBAN = d.Customers[1].Accounts[0].IBAN },
		"float money":           func(d *Data) { d.Customers[0].Accounts[0].Balance = "1e3" },
		"wrong currency":        func(d *Data) { d.Customers[0].Accounts[0].Currency = "ils" },
		"duplicate customer":    func(d *Data) { d.Customers[1].ID = d.Customers[0].ID },
		"real looking name":     func(d *Data) { d.Customers[0].Name = "Ahmad Khalil" },
		"no cell":               func(d *Data) { d.Tenants[0].Cell = "" },
		"merchant without plan": func(d *Data) { d.Merchants[0].FeePlan = "" },
	}
	for name, mutate := range cases {
		t.Run(name, func(t *testing.T) {
			d, err := Load(repoRoot(t))
			if err != nil {
				t.Fatal(err)
			}
			mutate(&d)
			if err := d.Validate(); err == nil {
				t.Fatal("accepted")
			}
		})
	}
}

func TestEventSchemasAreFoundForRegistration(t *testing.T) {
	s, err := EventSchemas(repoRoot(t))
	if err != nil {
		t.Fatal(err)
	}
	files, _ := filepath.Glob(filepath.Join(repoRoot(t), "contracts", "events", "*.avsc"))
	if len(s) != len(files) || len(s) < 12 {
		t.Fatalf("want one subject per schema file (%d), got %d", len(files), len(s))
	}
	if _, ok := s["facepal.payment.v1-value"]; !ok {
		t.Fatalf("payment subject missing: %v", keys(s))
	}
}

func TestLoadTenantsOnly(t *testing.T) {
	dir := t.TempDir()
	_ = os.MkdirAll(filepath.Join(dir, "tenants"), 0o755)
	_ = os.WriteFile(filepath.Join(dir, "tenants", "x.yaml"), []byte("id: x\ncell: cell-09\n"), 0o600)
	ts, err := LoadTenants(dir)
	if err != nil || len(ts) != 1 || ts[0].Cell != "cell-09" {
		t.Fatalf("got %v %v", ts, err)
	}
}

func keys(m map[string]string) string {
	var out []string
	for k := range m {
		out = append(out, k)
	}
	return strings.Join(out, ",")
}

// Stage W (ADR-0051): the load tests need thousands of payers, each with an account that a run
// cannot empty. The population is synthetic, valid and the same on every run.
func TestLoadPopulationIsSyntheticValidAndRepeatable(t *testing.T) {
	d, err := Load(repoRoot(t))
	if err != nil {
		t.Fatal(err)
	}
	pop, err := d.LoadPopulation("sbkb", 1200)
	if err != nil {
		t.Fatal(err)
	}
	if len(pop) != 1200 {
		t.Fatalf("%d customers, want 1200", len(pop))
	}
	if pop[0].ID != "cus_load_00001" || pop[1199].ID != "cus_load_01200" {
		t.Fatalf("ids %s .. %s", pop[0].ID, pop[1199].ID)
	}
	again, _ := d.LoadPopulation("sbkb", 1200)
	if again[7].Accounts[0].IBAN != pop[7].Accounts[0].IBAN {
		t.Fatal("the population changed between two calls")
	}
	d.Customers = append(d.Customers, pop...)
	if err := d.Validate(); err != nil {
		t.Fatalf("the population does not validate with the seed data: %v", err)
	}
	a := pop[0].Accounts[0]
	if a.Currency != "ILS" || a.Balance != "100000.00" || a.DailyLimit != "100000.00" {
		t.Fatalf("account %+v", a)
	}
	if _, err := d.LoadPopulation("nobank", 1); err == nil {
		t.Fatal("a population at an unknown bank was made")
	}
	if _, err := d.LoadPopulation("sbkb", 100000); err == nil {
		t.Fatal("more than 99,999 load customers were made")
	}
}
