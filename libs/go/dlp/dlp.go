// Package dlp finds card numbers in text (ADR-0025, 7(b)): the rule the token service's tests
// and tests/dlp apply to every database row and log line. A hit is a run of 13 to 19 digits,
// standing alone as a word or written in groups of four, that starts like a card of a major
// network (2 to 6) and passes the Luhn check. Hits are returned masked, never in full.
package dlp

import (
	"regexp"
	"strings"
)

var (
	plain   = regexp.MustCompile(`\b[0-9]{13,19}\b`)
	grouped = regexp.MustCompile(`\b[0-9]{4}(?:[ -][0-9]{4}){2}[ -][0-9]{1,7}\b`)
)

// Find returns every card-like number in text, masked to its first six and last four digits.
func Find(text string) []string {
	var hits []string
	for _, re := range []*regexp.Regexp{plain, grouped} {
		for _, m := range re.FindAllString(text, -1) {
			digits := strings.NewReplacer(" ", "", "-", "").Replace(m)
			if len(digits) < 13 || len(digits) > 19 || digits[0] < '2' || digits[0] > '6' || !Luhn(digits) {
				continue
			}
			hits = append(hits, Mask(digits))
		}
	}
	return hits
}

// Mask keeps the first six and last four digits, as PCI DSS allows to be shown.
func Mask(digits string) string {
	if len(digits) < 11 {
		return strings.Repeat("*", len(digits))
	}
	return digits[:6] + strings.Repeat("*", len(digits)-10) + digits[len(digits)-4:]
}

// Luhn reports whether digits (and only digits) pass the Luhn check.
func Luhn(digits string) bool {
	sum, double := 0, false
	for i := len(digits) - 1; i >= 0; i-- {
		d := int(digits[i] - '0')
		if d < 0 || d > 9 {
			return false
		}
		if double {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
		double = !double
	}
	return len(digits) > 0 && sum%10 == 0
}
