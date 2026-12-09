// Package money parses FacePal's wire form for money: a decimal string with exactly two
// fraction digits plus an ISO 4217 code (ADR-0005). Amounts are held as int64 minor units,
// never float64.
package money

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
)

var (
	amountRe   = regexp.MustCompile(`^(0|[1-9][0-9]{0,11})\.[0-9]{2}$`)
	currencyRe = regexp.MustCompile(`^[A-Z]{3}$`)
)

// Money is an amount in minor units and its currency.
type Money struct {
	Minor    int64
	Currency string
}

// Parse reads "87.50" and "ILS".
func Parse(amount, currency string) (Money, error) {
	if !amountRe.MatchString(amount) {
		return Money{}, fmt.Errorf("amount must be a decimal string with two fraction digits")
	}
	if !currencyRe.MatchString(currency) {
		return Money{}, fmt.Errorf("currency must be an ISO 4217 code")
	}
	whole, frac, _ := strings.Cut(amount, ".")
	w, err := strconv.ParseInt(whole, 10, 64)
	if err != nil {
		return Money{}, err
	}
	f, _ := strconv.ParseInt(frac, 10, 64)
	return Money{Minor: w*100 + f, Currency: currency}, nil
}

// String returns the wire form of the amount, e.g. "87.50".
func (m Money) String() string {
	return fmt.Sprintf("%d.%02d", m.Minor/100, m.Minor%100)
}
