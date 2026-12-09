package simkit

import (
	"net/http/httptest"
	"testing"
)

func TestArmedScenariosAreUsedInOrderAndConsumed(t *testing.T) {
	b := NewBook("no-funds", "timeout", "delay:")
	if err := b.Arm("PS1", "timeout", 1); err != nil {
		t.Fatal(err)
	}
	_ = b.Arm("PS1", "no-funds", 2)
	got := []string{b.Take("PS1"), b.Take("PS1"), b.Take("PS1"), b.Take("PS1")}
	want := []string{"timeout", "no-funds", "no-funds", ""}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("take %d: got %q want %q", i, got[i], want[i])
		}
	}
}

func TestPersistentScenario(t *testing.T) {
	b := NewBook("no-funds")
	_ = b.Arm("PS1", "no-funds", -1)
	for i := 0; i < 5; i++ {
		if b.Take("PS1") != "no-funds" {
			t.Fatal("persistent scenario used up")
		}
	}
}

func TestHeaderWinsAndUnknownIsRefused(t *testing.T) {
	b := NewBook("no-funds", "delay:")
	_ = b.Arm("PS1", "no-funds", 1)
	r := httptest.NewRequest("POST", "/", nil)
	r.Header.Set(Header, "delay:2s")
	if s, err := b.Pick(r, "PS1"); err != nil || s != "delay:2s" {
		t.Fatalf("got %q %v", s, err)
	}
	r.Header.Set(Header, "explode")
	if _, err := b.Pick(r, "PS1"); err == nil {
		t.Fatal("unknown scenario accepted")
	}
	if err := b.Arm("PS1", "explode", 1); err == nil {
		t.Fatal("unknown scenario armed")
	}
}
