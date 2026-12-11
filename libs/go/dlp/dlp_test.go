package dlp

import "testing"

func TestFindsCardNumbers(t *testing.T) {
	for _, text := range []string{
		`{"pan":"4111111111111111"}`,
		"key=link-5555555555554444 ok",
		"card 4111 1111 1111 1111 seen",
		"card 5555-5555-5555-4444",
		"amex 378282246310005.",
		"visa13 4222222222222 end",
	} {
		hits := Find(text)
		if len(hits) != 1 {
			t.Fatalf("%q: %v", text, hits)
		}
		if h := hits[0]; len(h) < 13 || h[6] != '*' {
			t.Fatalf("%q: hit not masked: %s", text, h)
		}
	}
}

func TestIgnoresWhatIsNotACard(t *testing.T) {
	for _, text := range []string{
		"4111111111111112", // Luhn fails
		"ts=1765400000000000000 key=e2e-1765400000000000018-3", // nanoseconds: not a card IIN
		"PS86SBKB000000000000000000002",                        // IBAN digits glued to letters
		"sha=9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
		"411111111111",         // 12 digits
		"41111111111111111111", // 20 digits
		"ctr_01JF8Q2K9D4X7M5N3P2R6S8T0D",
	} {
		if hits := Find(text); len(hits) != 0 {
			t.Fatalf("%q: %v", text, hits)
		}
	}
}

func TestLuhn(t *testing.T) {
	if !Luhn("4111111111111111") || Luhn("4111111111111112") || Luhn("") || Luhn("41x1") {
		t.Fatal("luhn")
	}
}
