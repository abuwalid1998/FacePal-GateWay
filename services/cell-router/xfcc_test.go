package main

import "testing"

func TestSubjectFromXFCC(t *testing.T) {
	cases := map[string]string{
		`Hash=ab;Subject="CN=connector.sbka.sandbox.facepal.test"`:              "CN=connector.sbka.sandbox.facepal.test",
		`By=spiffe://x;Hash=ab;Subject="CN=a,O=Bank, Inc.;OU=x";URI=spiffe://y`: "CN=a,O=Bank, Inc.;OU=x",
		`Hash=ab;Subject="CN=first",Hash=cd;Subject="CN=second"`:                "CN=first",
		`Hash=ab,Hash=cd;Subject="CN=proxy-only"`:                               "",
		`Hash=ab`: "",
		``:        "",
	}
	for in, want := range cases {
		if got := subjectFromXFCC(in); got != want {
			t.Errorf("%q: got %q want %q", in, got, want)
		}
	}
}

func FuzzSubjectFromXFCC(f *testing.F) {
	f.Add(`Hash=ab;Subject="CN=a,O=b"`)
	f.Fuzz(func(t *testing.T, s string) { _ = subjectFromXFCC(s) })
}
