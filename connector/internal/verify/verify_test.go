package verify

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

var now = time.Date(2026, 12, 9, 10, 0, 0, 0, time.UTC)

type signer struct {
	kid string
	key *ecdsa.PrivateKey
}

func newSigner(t *testing.T, kid string) signer {
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return signer{kid, k}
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

func (s signer) sign(claims map[string]any) string {
	p, _ := json.Marshal(claims)
	return s.signRaw(`{"alg":"ES256","kid":"`+s.kid+`","typ":"facepal-instruction+jwt"}`, string(p))
}

type keys map[string]*ecdsa.PublicKey

func (k keys) Key(_ context.Context, kid string) (*ecdsa.PublicKey, error) {
	if pk, ok := k[kid]; ok {
		return pk, nil
	}
	return nil, errUnknownKey
}

func instruct() map[string]any {
	return map[string]any{
		"iss": "facepal", "aud": "sbkb", "iat": now.Unix(), "exp": now.Add(time.Minute).Unix(),
		"jti": "jti_01JF8Q2K9D4X7M5N3P2R6S8T0A", "act": "instruct", "idempotency_key": "ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
		"payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "end_to_end_id": "FPL20261209100000ABCDEFGHJKMNPQRS",
		"amount": "87.50", "currency": "ILS", "fpid_bank_ref": "acct_tok_cus_002_1",
		"merchant_iban": "PS92SBKA000000000000000000101", "merchant_bic": "SBKAPS22", "merchant_name": "Coffee Corner",
		"step_up_confirmed": false,
	}
}

func with(base map[string]any, kv ...any) map[string]any {
	out := map[string]any{}
	for k, v := range base {
		out[k] = v
	}
	for i := 0; i < len(kv); i += 2 {
		if kv[i+1] == nil {
			delete(out, kv[i].(string))
		} else {
			out[kv[i].(string)] = kv[i+1]
		}
	}
	return out
}

func TestOnlyFacePalsInstructionsForThisBankPass(t *testing.T) {
	fp := newSigner(t, "instruction-key-1")
	other := newSigner(t, "instruction-key-1") // same kid, another key
	v := &Verifier{Keys: keys{fp.kid: &fp.key.PublicKey}, Issuer: "facepal", Audience: "sbkb",
		Now: func() time.Time { return now }, MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second}
	ctx := context.Background()

	c, err := v.Verify(ctx, fp.sign(instruct()))
	if err != nil || c.Instruction().DebtorRef != "acct_tok_cus_002_1" || c.Instruction().Amount != "87.50" {
		t.Fatalf("a good instruction: %+v %v", c, err)
	}
	inquiry := map[string]any{"iss": "facepal", "aud": "sbkb", "iat": now.Unix(), "exp": now.Add(time.Minute).Unix(),
		"jti": "jti_01JF8Q2K9D4X7M5N3P2R6S8T0B", "act": "inquire", "idempotency_key": "inq-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A-1",
		"payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"}
	if _, err := v.Verify(ctx, fp.sign(inquiry)); err != nil {
		t.Fatalf("an inquiry: %v", err)
	}
	refund := with(instruct(), "payment_id", "rf_01JF8Q2K9D4X7M5N3P2R6S8T0C", "fpid_bank_ref", nil, "merchant_iban", nil,
		"merchant_bic", nil, "merchant_name", nil, "step_up_confirmed", nil, "original_end_to_end_id", "FPL20261209090000ABCDEFGHJKMNPQRS")
	if _, err := v.Verify(ctx, fp.sign(refund)); err != nil {
		t.Fatalf("a refund: %v", err)
	}

	bad := map[string]string{
		"signed by another key":      other.sign(instruct()),
		"for another bank":           fp.sign(with(instruct(), "aud", "sbka")),
		"another issuer":             fp.sign(with(instruct(), "iss", "someone")),
		"expired":                    fp.sign(with(instruct(), "iat", now.Add(-3*time.Minute).Unix(), "exp", now.Add(-time.Minute).Unix())),
		"issued in the future":       fp.sign(with(instruct(), "iat", now.Add(2*time.Minute).Unix(), "exp", now.Add(3*time.Minute).Unix())),
		"valid too long":             fp.sign(with(instruct(), "exp", now.Add(time.Hour).Unix())),
		"no jti":                     fp.sign(with(instruct(), "jti", nil)),
		"an unknown action":          fp.sign(with(instruct(), "act", "transfer")),
		"an amount as a number":      fp.sign(with(instruct(), "amount", 87.5)),
		"an amount without decimals": fp.sign(with(instruct(), "amount", "87")),
		"an unknown claim":           fp.sign(with(instruct(), "face_template", "x")),
		"an inquiry carrying money":  fp.sign(with(inquiry, "amount", "1.00")),
		"a refund naming an account": fp.sign(with(refund, "fpid_bank_ref", "acct_tok_cus_002_1")),
		"a payment without a debtor": fp.sign(with(instruct(), "fpid_bank_ref", nil)),
		"alg none":                   "eyJhbGciOiJub25lIiwia2lkIjoiaW5zdHJ1Y3Rpb24ta2V5LTEiLCJ0eXAiOiJmYWNlcGFsLWluc3RydWN0aW9uK2p3dCJ9." + b64([]byte(`{}`)) + ".",
		"a jwk in the header":        fp.signRaw(`{"alg":"ES256","kid":"instruction-key-1","typ":"facepal-instruction+jwt","jwk":{}}`, mustJSON(instruct())),
		"another typ":                fp.signRaw(`{"alg":"ES256","kid":"instruction-key-1","typ":"JWT"}`, mustJSON(instruct())),
		"a duplicate kid":            fp.signRaw(`{"alg":"ES256","kid":"x","kid":"instruction-key-1","typ":"facepal-instruction+jwt"}`, mustJSON(instruct())),
		"a duplicate claim":          fp.signRaw(`{"alg":"ES256","kid":"instruction-key-1","typ":"facepal-instruction+jwt"}`, strings.Replace(mustJSON(instruct()), `"aud":"sbkb"`, `"aud":"sbka","aud":"sbkb"`, 1)),
		"an unknown kid":             newSigner(t, "kid-9").sign(instruct()),
		"two parts":                  "abc.def",
	}
	good := fp.sign(instruct())
	parts := strings.Split(good, ".")
	sig, _ := base64.RawURLEncoding.DecodeString(parts[2])
	bad["a DER signature"] = parts[0] + "." + parts[1] + "." + b64(append([]byte{0x30, 0x44}, sig...))
	bad["padded base64"] = parts[0] + "." + parts[1] + "=" + "." + parts[2]
	for name, token := range bad {
		if _, err := v.Verify(ctx, token); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v, want ErrInvalid", name, err)
		} else if strings.Contains(err.Error(), token) {
			t.Errorf("%s: the error repeats the token", name)
		}
	}
}

func mustJSON(v any) string { b, _ := json.Marshal(v); return string(b) }

func TestTheKeySetIsFetchedSparinglyAndKeepsOnlyPublicSigningKeys(t *testing.T) {
	fp := newSigner(t, "instruction-key-1")
	pub := fp.key.PublicKey
	var fetches atomic.Int32
	up := true
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fetches.Add(1)
		if !up {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		x, y := make([]byte, 32), make([]byte, 32)
		pub.X.FillBytes(x)
		pub.Y.FillBytes(y)
		_ = json.NewEncoder(w).Encode(map[string]any{"keys": []map[string]string{
			{"kty": "EC", "crv": "P-256", "kid": fp.kid, "use": "sig", "alg": "ES256", "x": b64(x), "y": b64(y)},
			{"kty": "EC", "crv": "P-256", "kid": "leaked", "x": b64(x), "y": b64(y), "d": "AAAA"},
			{"kty": "RSA", "kid": "rsa-1", "n": "AQAB", "e": "AQAB"},
			{"kty": "EC", "crv": "P-256", "kid": "off-curve", "x": b64(x), "y": b64(x)},
		}})
	}))
	defer srv.Close()
	clock := now
	j := NewJWKS(srv.URL, srv.Client())
	j.Now = func() time.Time { return clock }
	ctx := context.Background()
	if k, err := j.Key(ctx, fp.kid); err != nil || !k.Equal(&pub) {
		t.Fatalf("key: %v", err)
	}
	for _, kid := range []string{"leaked", "rsa-1", "off-curve", "forged-1", "forged-2"} {
		if _, err := j.Key(ctx, kid); !errors.Is(err, errUnknownKey) {
			t.Errorf("%s: %v", kid, err)
		}
	}
	if fetches.Load() != 1 {
		t.Fatalf("%d fetches; unknown kids must not refetch within 30 s", fetches.Load())
	}
	clock = clock.Add(31 * time.Second)
	_, _ = j.Key(ctx, "forged-3")
	if fetches.Load() != 2 {
		t.Fatalf("%d fetches after 31 s", fetches.Load())
	}
	up = false
	clock = clock.Add(11 * time.Minute)
	if _, err := j.Key(ctx, fp.kid); err != nil {
		t.Fatalf("a known key while the gateway is away: %v", err)
	}
	clock = clock.Add(time.Minute)
	if _, err := j.Key(ctx, "new-kid"); err == nil || errors.Is(err, errUnknownKey) {
		t.Fatalf("an unknown kid while the gateway is away should be 'unavailable': %v", err)
	}
}

// The contract's example (contracts/examples/instruction-claims.valid.json) passes this verifier,
// so the schema and the code cannot drift apart unnoticed.
func TestTheContractExampleVerifies(t *testing.T) {
	raw, err := os.ReadFile("../../../contracts/examples/instruction-claims.valid.json")
	if err != nil {
		t.Fatal(err)
	}
	var claims map[string]any
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err := dec.Decode(&claims); err != nil {
		t.Fatal(err)
	}
	fp := newSigner(t, "k1")
	iat, _ := claims["iat"].(json.Number).Int64()
	v := &Verifier{Keys: keys{fp.kid: &fp.key.PublicKey}, Issuer: "facepal", Audience: claims["aud"].(string),
		Now: func() time.Time { return time.Unix(iat+10, 0) }, MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second}
	got, err := v.Verify(context.Background(), fp.sign(claims))
	if err != nil {
		t.Fatalf("the contract's example is refused: %v", err)
	}
	if in := got.Instruction(); in.Amount != "87.50" || in.DebtorRef != "acct_tok_cus_002_1" || in.CreditorIBAN != claims["merchant_iban"] {
		t.Fatalf("%+v", in)
	}
}

// RS-06 (ADR-0047): a recall names only the original transfer and an ISO 20022 reason.
func TestRS06ARecallNamesOnlyTheOriginalTransferAndAReason(t *testing.T) {
	fp := newSigner(t, "instruction-key-1")
	v := &Verifier{Keys: keys{fp.kid: &fp.key.PublicKey}, Issuer: "facepal", Audience: "sbkb",
		Now: func() time.Time { return now }, MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second}
	ctx := context.Background()
	recall := map[string]any{"iss": "facepal", "aud": "sbkb", "iat": now.Unix(), "exp": now.Add(time.Minute).Unix(),
		"jti": "jti_01JF8Q2K9D4X7M5N3P2R6S8T0D", "act": "recall", "idempotency_key": "rcl-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A-1",
		"payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "original_end_to_end_id": "FPL20261209100000ABCDEFGHJKMNPQRS", "reason_code": "DUPL"}
	c, err := v.Verify(ctx, fp.sign(recall))
	if err != nil || c.ReasonCode != "DUPL" || c.OriginalEndToEndID != "FPL20261209100000ABCDEFGHJKMNPQRS" {
		t.Fatalf("a recall: %+v %v", c, err)
	}
	for _, code := range []string{"FRAD", "TECH", "CUST", "AM09"} {
		if _, err := v.Verify(ctx, fp.sign(with(recall, "reason_code", code))); err != nil {
			t.Errorf("reason %s: %v", code, err)
		}
	}
	bad := map[string]map[string]any{
		"no reason":                   with(recall, "reason_code", nil),
		"an unknown reason":           with(recall, "reason_code", "NOPE"),
		"no original transfer":        with(recall, "original_end_to_end_id", nil),
		"a recall carrying money":     with(recall, "amount", "1.00"),
		"a recall naming an account":  with(recall, "fpid_bank_ref", "acct_tok_cus_002_1"),
		"a recall of a refund":        with(recall, "payment_id", "rf_01JF8Q2K9D4X7M5N3P2R6S8T0C"),
		"a recall naming a merchant":  with(recall, "merchant_iban", "PS92SBKA000000000000000000101"),
		"a payment carrying a reason": with(instruct(), "reason_code", "DUPL"),
		"an inquiry carrying reason":  {"iss": "facepal", "aud": "sbkb", "iat": now.Unix(), "exp": now.Add(time.Minute).Unix(), "jti": "jti_01JF8Q2K9D4X7M5N3P2R6S8T0E", "act": "inquire", "idempotency_key": "inq-1", "payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "reason_code": "DUPL"},
	}
	for name, claims := range bad {
		if _, err := v.Verify(ctx, fp.sign(claims)); !errors.Is(err, ErrInvalid) {
			t.Errorf("%s: %v, want ErrInvalid", name, err)
		}
	}
}

// TX-05 (ADR-0075): a request for a payment's messages names the payment and nothing else.
func TestTX05AMessageRequestNamesOnlyThePayment(t *testing.T) {
	fp := newSigner(t, "instruction-key-1")
	v := &Verifier{Keys: keys{fp.kid: &fp.key.PublicKey}, Issuer: "facepal", Audience: "sbkb",
		Now: func() time.Time { return now }, MaxLifetime: 5 * time.Minute, Skew: 30 * time.Second}
	ask := map[string]any{"iss": "facepal", "aud": "sbkb", "iat": now.Unix(), "exp": now.Add(time.Minute).Unix(),
		"jti": "jti_01JF8Q2K9D4X7M5N3P2R6S8T0F", "act": "messages", "idempotency_key": "msg-1", "payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"}
	if _, err := v.Verify(context.Background(), fp.sign(ask)); err != nil {
		t.Fatal(err)
	}
	for k, x := range map[string]any{"amount": "1.00", "reason_code": "DUPL", "original_end_to_end_id": "FPL1"} {
		if _, err := v.Verify(context.Background(), fp.sign(with(ask, k, x))); !errors.Is(err, ErrInvalid) {
			t.Errorf("with %s: %v, want ErrInvalid", k, err)
		}
	}
}
