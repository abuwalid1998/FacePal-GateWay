// Package seed holds the synthetic sandbox data (tenants, merchants, customers) and the rules
// that keep it synthetic. The simulators and the seed job both read it from here.
package seed

import (
	"errors"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
	"gopkg.in/yaml.v3"
)

// Tenant is one bank (libs/go/tenants).
type Tenant = tenants.Tenant

type Merchant struct {
	ID        string   `yaml:"id" json:"id"`
	Name      string   `yaml:"name" json:"name"`
	MCC       string   `yaml:"mcc" json:"mcc"`
	Bank      string   `yaml:"bank" json:"bank"`
	IBAN      string   `yaml:"iban" json:"iban"`
	FeePlan   string   `yaml:"fee_plan" json:"fee_plan"` // FacePal's plan for the merchant (ADR-0036)
	Terminals []string `yaml:"terminals" json:"terminals"`
}

type Account struct {
	IBAN       string `yaml:"iban" json:"iban"`
	Currency   string `yaml:"currency" json:"currency"`
	Balance    string `yaml:"balance" json:"balance"`
	DailyLimit string `yaml:"daily_limit" json:"daily_limit"`
}

type Customer struct {
	ID         string    `yaml:"id" json:"id"`
	Name       string    `yaml:"name" json:"name"`
	NationalID string    `yaml:"national_id" json:"national_id"`
	Bank       string    `yaml:"bank" json:"bank"`
	Accounts   []Account `yaml:"accounts" json:"accounts"`
}

type Data struct {
	Tenants   []Tenant   `json:"tenants"`
	Merchants []Merchant `json:"merchants"`
	Customers []Customer `json:"customers"`
}

// Load reads tenants/*.yaml and sim/seed/data/*.yaml under the repository root.
func Load(root string) (Data, error) {
	var d Data
	var err error
	if d.Tenants, err = LoadTenants(root); err != nil {
		return d, err
	}
	var m struct {
		Merchants []Merchant `yaml:"merchants"`
	}
	if err := readYAML(filepath.Join(root, "sim/seed/data/merchants.yaml"), &m); err != nil {
		return d, err
	}
	var c struct {
		Customers []Customer `yaml:"customers"`
	}
	if err := readYAML(filepath.Join(root, "sim/seed/data/customers.yaml"), &c); err != nil {
		return d, err
	}
	d.Merchants, d.Customers = m.Merchants, c.Customers
	return d, nil
}

// LoadTenants reads every tenants/*.yaml file, sorted by file name.
func LoadTenants(root string) ([]Tenant, error) {
	return tenants.Load(filepath.Join(root, "tenants"))
}

var syntheticName = regexp.MustCompile(`^(Test Customer \d{3}|Sandbox .+)$`)

// Validate refuses anything that could be mistaken for real data or that would break a payment.
func (d Data) Validate() error {
	var errs []error
	bad := func(format string, a ...any) { errs = append(errs, fmt.Errorf(format, a...)) }
	ids := map[string]bool{}
	unique := func(id string) {
		if ids[id] {
			bad("duplicate id %s", id)
		}
		ids[id] = true
	}
	banks := map[string]Tenant{}
	for _, t := range d.Tenants {
		unique(t.ID)
		banks[t.ID] = t
		if !t.Synthetic {
			bad("tenant %s is not marked synthetic", t.ID)
		}
		if t.Cell == "" || len(t.BankCode) != 4 {
			bad("tenant %s needs a cell and a 4-letter bank code", t.ID)
		}
	}
	checkIBAN := func(owner, bank, iban string) {
		t, ok := banks[bank]
		switch {
		case !ok:
			bad("%s: unknown bank %q", owner, bank)
		case !ValidIBAN(iban):
			bad("%s: invalid IBAN", owner)
		case iban[4:8] != t.BankCode:
			bad("%s: IBAN is not at bank %s", owner, bank)
		}
	}
	for _, m := range d.Merchants {
		unique(m.ID)
		checkIBAN(m.ID, m.Bank, m.IBAN)
		if !syntheticName.MatchString(m.Name) {
			bad("%s: name must start with Sandbox", m.ID)
		}
		if m.FeePlan == "" {
			bad("%s: needs a fee_plan (platform/billing/fee-plans.yaml)", m.ID)
		}
	}
	for _, c := range d.Customers {
		unique(c.ID)
		if !syntheticName.MatchString(c.Name) {
			bad("%s: name must be a Test Customer placeholder", c.ID)
		}
		for _, a := range c.Accounts {
			checkIBAN(c.ID, c.Bank, a.IBAN)
			for _, v := range []string{a.Balance, a.DailyLimit} {
				if _, err := money.Parse(v, a.Currency); err != nil {
					bad("%s: %v", c.ID, err)
				}
			}
		}
	}
	return errors.Join(errs...)
}

// ValidIBAN checks a Palestinian IBAN (29 characters) with the ISO 13616 mod-97 checksum.
func ValidIBAN(iban string) bool {
	if len(iban) != 29 || !strings.HasPrefix(iban, "PS") {
		return false
	}
	var digits strings.Builder
	for _, r := range iban[4:] + iban[:4] {
		switch {
		case r >= '0' && r <= '9':
			digits.WriteRune(r)
		case r >= 'A' && r <= 'Z':
			fmt.Fprintf(&digits, "%d", r-'A'+10)
		default:
			return false
		}
	}
	n, ok := new(big.Int).SetString(digits.String(), 10)
	return ok && new(big.Int).Mod(n, big.NewInt(97)).Int64() == 1
}

// EventSchemas maps schema-registry subjects (<topic>-value) to Avro schema text.
func EventSchemas(root string) (map[string]string, error) {
	files, err := filepath.Glob(filepath.Join(root, "contracts/events/*.avsc"))
	if err != nil {
		return nil, err
	}
	out := map[string]string{}
	for _, f := range files {
		b, err := os.ReadFile(f)
		if err != nil {
			return nil, err
		}
		family := strings.TrimSuffix(filepath.Base(f), ".avsc")
		out["facepal."+family+".v1-value"] = string(b)
	}
	return out, nil
}

func readYAML(path string, v any) error {
	b, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if err := yaml.Unmarshal(b, v); err != nil {
		return fmt.Errorf("%s: %w", path, err)
	}
	return nil
}
