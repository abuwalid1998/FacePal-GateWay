package money

import "testing"

func TestParseRoundTrip(t *testing.T) {
	for _, s := range []string{"0.00", "0.05", "87.50", "1000.00", "999999999999.99"} {
		m, err := Parse(s, "ILS")
		if err != nil {
			t.Fatalf("%s: %v", s, err)
		}
		if m.String() != s {
			t.Fatalf("round trip %s -> %s", s, m.String())
		}
	}
}

func TestParseRejects(t *testing.T) {
	for _, s := range []string{"87.5", "87", "-1.00", "1e3", "087.50", "1.000", ""} {
		if _, err := Parse(s, "ILS"); err == nil {
			t.Fatalf("accepted %q", s)
		}
	}
	if _, err := Parse("1.00", "ils"); err == nil {
		t.Fatal("accepted lowercase currency")
	}
}

func FuzzParse(f *testing.F) {
	f.Add("87.50")
	f.Fuzz(func(t *testing.T, s string) {
		m, err := Parse(s, "ILS")
		if err == nil && m.String() != s {
			t.Fatalf("round trip %q -> %q", s, m.String())
		}
	})
}
