package actor

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

var now = time.Unix(1_800_000_000, 0)

type signer struct {
	key *ecdsa.PrivateKey
	kid string
}

func newSigner(t *testing.T) signer {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return signer{k, "dashboard-bff-v1"}
}

func b64(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

func (s signer) signRaw(header, payload string) string {
	in := b64([]byte(header)) + "." + b64([]byte(payload))
	d := sha256.Sum256([]byte(in))
	r, ss, _ := ecdsa.Sign(rand.Reader, s.key, d[:])
	sig := make([]byte, 64)
	r.FillBytes(sig[:32])
	ss.FillBytes(sig[32:])
	return in + "." + b64(sig)
}

func jti() string {
	b := make([]byte, 16)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

func claims(sub, role, op string) map[string]any {
	return map[string]any{
		"iss": "dashboard:sbka", "aud": Audience, "sub": sub, "role": role, "tenant": "sbka", "op": op,
		"iat": now.Unix(), "exp": now.Unix() + 60, "jti": jti(),
	}
}

func (s signer) sign(typ string, c map[string]any) string {
	p, _ := json.Marshal(c)
	return s.signRaw(fmt.Sprintf(`{"alg":"ES256","kid":%q,"typ":%q}`, s.kid, typ), string(p))
}

func verifier(s signer) *Verifier {
	return &Verifier{
		Keys:   TenantKeys{"sbka": {s.kid: &s.key.PublicKey}},
		Replay: &MemoryReplay{Now: func() time.Time { return now }},
		Now:    func() time.Time { return now },
	}
}

func code(err error) string {
	var e *Error
	if errors.As(err, &e) {
		return e.Code
	}
	if err == nil {
		return ""
	}
	return err.Error()
}

func TestAValidActorHeaderIsAccepted(t *testing.T) {
	s := newSigner(t)
	c, err := verifier(s).Actor(context.Background(), "sbka", "requestRecall", s.sign(ActorType, claims("u_1", "OPS", "requestRecall")))
	if err != nil || c.Sub != "u_1" || c.Role != "OPS" || c.Base != "OPS" {
		t.Fatalf("got %+v, %v", c, err)
	}
}

func TestActorRefusals(t *testing.T) {
	s := newSigner(t)
	other := newSigner(t)
	mutate := func(f func(map[string]any)) string {
		c := claims("u_1", "OPS", "requestRecall")
		f(c)
		return s.sign(ActorType, c)
	}
	good := claims("u_1", "OPS", "requestRecall")
	payload, _ := json.Marshal(good)
	cases := map[string]struct {
		header, want string
	}{
		"missing":             {"", "ACTOR_REQUIRED"},
		"another key":         {other.sign(ActorType, claims("u_1", "OPS", "requestRecall")), "ACTOR_INVALID"},
		"unknown kid":         {signer{s.key, "dashboard-bff-v9"}.sign(ActorType, claims("u_1", "OPS", "requestRecall")), "ACTOR_UNKNOWN_KEY"},
		"checker type":        {s.sign(CheckerType, claims("u_1", "OPS", "requestRecall")), "ACTOR_INVALID"},
		"alg none":            {s.signRaw(`{"alg":"none","kid":"dashboard-bff-v1","typ":"facepal-actor+jwt"}`, string(payload)), "ACTOR_INVALID"},
		"extra header member": {s.signRaw(`{"alg":"ES256","kid":"dashboard-bff-v1","typ":"facepal-actor+jwt","jku":"https://x"}`, string(payload)), "ACTOR_INVALID"},
		"duplicate claim":     {s.signRaw(`{"alg":"ES256","kid":"dashboard-bff-v1","typ":"facepal-actor+jwt"}`, strings.Replace(string(payload), `"sub":"u_1"`, `"sub":"u_1","sub":"u_2"`, 1)), "ACTOR_INVALID"},
		"unknown claim":       {mutate(func(c map[string]any) { c["admin"] = true }), "ACTOR_INVALID"},
		"other tenant":        {mutate(func(c map[string]any) { c["tenant"] = "sbkb"; c["iss"] = "dashboard:sbkb" }), "ACTOR_WRONG_TENANT"},
		"other audience":      {mutate(func(c map[string]any) { c["aud"] = "someone-else" }), "ACTOR_WRONG_TENANT"},
		"other operation":     {mutate(func(c map[string]any) { c["op"] = "requestRefund" }), "ACTOR_WRONG_OPERATION"},
		"expired":             {mutate(func(c map[string]any) { c["iat"] = now.Unix() - 120; c["exp"] = now.Unix() - 60 }), "ACTOR_EXPIRED"},
		"from the future":     {mutate(func(c map[string]any) { c["iat"] = now.Unix() + 30; c["exp"] = now.Unix() + 90 }), "ACTOR_INVALID"},
		"lives too long":      {mutate(func(c map[string]any) { c["exp"] = now.Unix() + 3600 }), "ACTOR_INVALID"},
		"bad jti":             {mutate(func(c map[string]any) { c["jti"] = "1" }), "ACTOR_INVALID"},
		"lower-case role":     {mutate(func(c map[string]any) { c["role"] = "ops" }), "ACTOR_INVALID"},
		"checker claims":      {mutate(func(c map[string]any) { c["action"] = "act_1" }), "ACTOR_INVALID"},
		"not a JWS":           {"abc.def", "ACTOR_INVALID"},
		"padded base64":       {s.sign(ActorType, claims("u_1", "OPS", "requestRecall")) + "=", "ACTOR_INVALID"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			_, err := verifier(s).Actor(context.Background(), "sbka", "requestRecall", tc.header)
			if code(err) != tc.want {
				t.Fatalf("want %s, got %v", tc.want, err)
			}
		})
	}
}

func TestATamperedPayloadFailsTheSignature(t *testing.T) {
	s := newSigner(t)
	h := s.sign(ActorType, claims("u_1", "OPS", "requestRecall"))
	parts := strings.Split(h, ".")
	c := claims("u_1", "SUP", "requestRecall")
	p, _ := json.Marshal(c)
	parts[1] = b64(p)
	if _, err := verifier(s).Actor(context.Background(), "sbka", "requestRecall", strings.Join(parts, ".")); code(err) != "ACTOR_INVALID" {
		t.Fatalf("got %v", err)
	}
}

func TestAHeaderIsUsedOnce(t *testing.T) {
	s := newSigner(t)
	v := verifier(s)
	h := s.sign(ActorType, claims("u_1", "OPS", "requestRecall"))
	if _, err := v.Actor(context.Background(), "sbka", "requestRecall", h); err != nil {
		t.Fatal(err)
	}
	if _, err := v.Actor(context.Background(), "sbka", "requestRecall", h); code(err) != "ACTOR_REPLAYED" {
		t.Fatalf("got %v", err)
	}
}

func TestCheckerRules(t *testing.T) {
	s := newSigner(t)
	body := []byte(`{"reason_code":"DUPL"}`)
	sum := sha256.Sum256(body)
	req := b64(sum[:])
	checker := func(sub, action, r string) string {
		c := claims(sub, "SUP", "requestRecall")
		c["action"], c["req"] = action, r
		return s.sign(CheckerType, c)
	}
	cases := map[string]struct{ header, want string }{
		"valid":            {checker("u_2", "act_1", req), ""},
		"missing":          {"", "CHECKER_REQUIRED"},
		"maker approves":   {checker("u_1", "act_1", req), "CHECKER_IS_MAKER"},
		"another action":   {checker("u_2", "act_2", req), "CHECKER_WRONG_ACTION"},
		"another body":     {checker("u_2", "act_1", b64(make([]byte, 32))), "CHECKER_WRONG_BODY"},
		"actor as checker": {s.sign(ActorType, claims("u_2", "SUP", "requestRecall")), "CHECKER_INVALID"},
	}
	for name, tc := range cases {
		t.Run(name, func(t *testing.T) {
			v := verifier(s)
			a, err := v.Actor(context.Background(), "sbka", "requestRecall", s.sign(ActorType, claims("u_1", "OPS", "requestRecall")))
			if err != nil {
				t.Fatal(err)
			}
			c, err := v.Checker(context.Background(), "sbka", "requestRecall", tc.header, a, "act_1", body)
			if code(err) != tc.want {
				t.Fatalf("want %q, got %v", tc.want, err)
			}
			if tc.want == "" && (c.Sub != "u_2" || c.Role != "SUP") {
				t.Fatalf("got %+v", c)
			}
		})
	}
}

func TestKeysComeFromTheTenantFile(t *testing.T) {
	s := newSigner(t)
	der, _ := x509.MarshalPKIXPublicKey(&s.key.PublicKey)
	p := string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
	keys, err := KeysFromTenants([]tenants.Tenant{{ID: "sbka", Dashboard: tenants.Dashboard{ActorKeys: []tenants.ActorKey{{Kid: s.kid, PEM: p}}}}})
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := keys.Key("sbka", s.kid); !ok {
		t.Fatal("key missing")
	}
	if _, ok := keys.Key("sbkb", s.kid); ok {
		t.Fatal("another bank must not have this key")
	}
	if _, err := KeysFromTenants([]tenants.Tenant{{ID: "x", Dashboard: tenants.Dashboard{ActorKeys: []tenants.ActorKey{{Kid: "k", PEM: "nope"}}}}}); err == nil {
		t.Fatal("a broken key must stop start-up")
	}
}
