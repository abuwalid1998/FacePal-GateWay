package schemeauth

import (
	"crypto/rand"
	"crypto/rsa"
	"strings"
	"testing"
	"time"
)

var at = time.Unix(1796990000, 0)

func TestXPayTokenMatchesAnIndependentHMAC(t *testing.T) {
	// python3: hmac.new(secret, ts + "provisionedTokens" + "apiKey=K1" + body, sha256)
	got := XPayToken([]byte("sandbox-shared-secret"), at, "/vts/provisionedTokens", "apiKey=K1", []byte(`{"a":1}`))
	want := "xv2:1796990000:693d388bdac993c6c68752ac17c44af0dd7237b0232739cd51aa10bdf275b12f"
	if got != want {
		t.Fatalf("got %s\nwant %s", got, want)
	}
}

func TestXPayTokenVerification(t *testing.T) {
	secret := []byte("s3cret")
	body := []byte(`{"tokenStatus":"SUSPENDED"}`)
	tok := XPayToken(secret, at, "/vts/notifications", "", body)
	if err := VerifyXPayToken(secret, tok, at.Add(time.Minute), 2*time.Minute, "/vts/notifications", "", body); err != nil {
		t.Fatal(err)
	}
	for name, check := range map[string]func() error{
		"other body": func() error {
			return VerifyXPayToken(secret, tok, at, time.Minute, "/vts/notifications", "", []byte(`{}`))
		},
		"other path": func() error { return VerifyXPayToken(secret, tok, at, time.Minute, "/vts/other", "", body) },
		"other secret": func() error {
			return VerifyXPayToken([]byte("x"), tok, at, time.Minute, "/vts/notifications", "", body)
		},
		"too old": func() error {
			return VerifyXPayToken(secret, tok, at.Add(10*time.Minute), time.Minute, "/vts/notifications", "", body)
		},
		"malformed": func() error {
			return VerifyXPayToken(secret, "xv1:1:ab", at, time.Minute, "/vts/notifications", "", body)
		},
	} {
		if check() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestBaseStringFollowsRFC5849(t *testing.T) {
	got, err := BaseString("post", "HTTPS://Api.Example.com:443/mdes/x?b=2&a2=x&a=1+2&a=%3D", map[string]string{"oauth_nonce": "n 1"})
	if err != nil {
		t.Fatal(err)
	}
	// Lower-case scheme and host, default port dropped, parameters sorted by name then value
	// ("a" before "a2"; "%3D" before "1%202") and encoded twice.
	want := "POST&https%3A%2F%2Fapi.example.com%2Fmdes%2Fx&a%3D%253D%26a%3D1%25202%26a2%3Dx%26b%3D2%26oauth_nonce%3Dn%25201"
	if got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}

func TestOAuth1SignsAndVerifies(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048) // generated at test time, never committed
	if err != nil {
		t.Fatal(err)
	}
	o := OAuth1{ConsumerKey: "ck_sandbox!abc", Key: key, Now: func() time.Time { return at }}
	url := "https://sandbox.api.mastercard.example/mdes/digitization/static/1/0/tokenize"
	body := []byte(`{"requestId":"r1"}`)
	h, err := o.Header("POST", url, body)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(h, "OAuth ") || !strings.Contains(h, `oauth_consumer_key="ck_sandbox%21abc"`) {
		t.Fatalf("header %s", h)
	}
	nonce, err := VerifyOAuth1(h, "ck_sandbox!abc", &key.PublicKey, at, time.Minute, "POST", url, body)
	if err != nil || nonce == "" {
		t.Fatalf("verify: %v nonce %q", err, nonce)
	}
	other, _ := rsa.GenerateKey(rand.Reader, 2048)
	for name, check := range map[string]func() error{
		"other body": func() error {
			_, e := VerifyOAuth1(h, "ck_sandbox!abc", &key.PublicKey, at, time.Minute, "POST", url, []byte(`{}`))
			return e
		},
		"other url": func() error {
			_, e := VerifyOAuth1(h, "ck_sandbox!abc", &key.PublicKey, at, time.Minute, "POST", url+"x", body)
			return e
		},
		"other key": func() error {
			_, e := VerifyOAuth1(h, "ck_sandbox!abc", &other.PublicKey, at, time.Minute, "POST", url, body)
			return e
		},
		"other consumer": func() error {
			_, e := VerifyOAuth1(h, "ck_other", &key.PublicKey, at, time.Minute, "POST", url, body)
			return e
		},
		"too old": func() error {
			_, e := VerifyOAuth1(h, "ck_sandbox!abc", &key.PublicKey, at.Add(time.Hour), time.Minute, "POST", url, body)
			return e
		},
		"not oauth": func() error {
			_, e := VerifyOAuth1("Bearer x", "ck_sandbox!abc", &key.PublicKey, at, time.Minute, "POST", url, body)
			return e
		},
	} {
		if check() == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}
