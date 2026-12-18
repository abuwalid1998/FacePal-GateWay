package seed

import (
	"fmt"
	"math/big"
)

// LoadPopulation makes n synthetic payers at one bank for the load tests (stage W, ADR-0051):
// cus_load_00001 onwards, "Sandbox Load Customer" names, one ILS account each with 100,000.00
// and the same daily limit, so a run never empties an account. The IBANs are valid and the same
// on every call; the bank simulator adds them when LOAD_CUSTOMERS is set.
func (d Data) LoadPopulation(bank string, n int) ([]Customer, error) {
	if n < 0 || n > 99999 {
		return nil, fmt.Errorf("load population: %d customers, at most 99,999", n)
	}
	var code string
	for _, t := range d.Tenants {
		if t.ID == bank {
			code = t.BankCode
		}
	}
	if code == "" {
		return nil, fmt.Errorf("load population: unknown bank %q", bank)
	}
	out := make([]Customer, 0, n)
	for i := 1; i <= n; i++ {
		out = append(out, Customer{
			ID:         fmt.Sprintf("cus_load_%05d", i),
			Name:       fmt.Sprintf("Sandbox Load Customer %05d", i),
			NationalID: fmt.Sprintf("8%08d", i),
			Bank:       bank,
			Accounts: []Account{{
				IBAN: iban(code, fmt.Sprintf("7%020d", i)), Currency: "ILS", Balance: "100000.00", DailyLimit: "100000.00",
			}},
		})
	}
	return out, nil
}

// iban builds a Palestinian IBAN from a bank code and a 21-digit account number (ISO 13616).
func iban(code, account string) string {
	var digits string
	for _, r := range code + account + "PS00" {
		if r >= 'A' && r <= 'Z' {
			digits += fmt.Sprintf("%d", r-'A'+10)
		} else {
			digits += string(r)
		}
	}
	n, _ := new(big.Int).SetString(digits, 10)
	check := 98 - new(big.Int).Mod(n, big.NewInt(97)).Int64()
	return fmt.Sprintf("PS%02d%s%s", check, code, account)
}
