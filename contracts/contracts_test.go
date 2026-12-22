// Package contracts checks the rules every FacePal contract must keep (CLAUDE.md and
// docs/design/solution-design.md 4.10). Run with `make test-contracts`.
package contracts

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"sort"
	"strings"
	"testing"

	"github.com/hamba/avro/v2"
	"github.com/santhosh-tekuri/jsonschema/v6"
	"gopkg.in/yaml.v3"
)

var specs = []string{"openapi/payment-v1.yaml", "openapi/merchant-v1.yaml", "openapi/gateway-v1.yaml", "openapi/risk-v1.yaml",
	"openapi/token-v1.yaml", "connector/connector-v1.yaml", pciAcquiring}

// pciAcquiring is the only contract allowed to carry a network token's digits (ADR-0025).
const pciAcquiring = "pci/card-acquiring-v1.yaml"

func load(t *testing.T, path string) map[string]any {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if err := yaml.Unmarshal(b, &doc); err != nil {
		t.Fatalf("%s: %v", path, err)
	}
	return doc
}

// lookup resolves a local JSON pointer such as #/components/schemas/Money.
func lookup(doc map[string]any, ref string) (any, bool) {
	if !strings.HasPrefix(ref, "#/") {
		return nil, false
	}
	var cur any = doc
	for _, part := range strings.Split(strings.TrimPrefix(ref, "#/"), "/") {
		m, ok := cur.(map[string]any)
		if !ok {
			return nil, false
		}
		cur, ok = m[strings.ReplaceAll(strings.ReplaceAll(part, "~1", "/"), "~0", "~")]
		if !ok {
			return nil, false
		}
	}
	return cur, true
}

func walk(v any, path string, fn func(path string, m map[string]any)) {
	switch x := v.(type) {
	case map[string]any:
		fn(path, x)
		for k, c := range x {
			walk(c, path+"/"+k, fn)
		}
	case []any:
		for i, c := range x {
			walk(c, path+"/"+string(rune('0'+i%10)), fn)
		}
	}
}

func TestEveryRefResolves(t *testing.T) {
	for _, s := range specs {
		doc := load(t, s)
		walk(doc, "", func(p string, m map[string]any) {
			if ref, ok := m["$ref"].(string); ok {
				if _, found := lookup(doc, ref); !found {
					t.Errorf("%s%s: unresolved $ref %s", s, p, ref)
				}
			}
		})
	}
}

func TestEveryWriteTakesAnIdempotencyKey(t *testing.T) {
	for _, s := range specs {
		doc := load(t, s)
		paths, _ := doc["paths"].(map[string]any)
		for p, item := range paths {
			for method, op := range item.(map[string]any) {
				if method != "post" && method != "put" && method != "patch" {
					continue
				}
				// A card scheme's callback is defined by the scheme (ADR-0025): it cannot carry our
				// header, so it must say what makes a repeat harmless.
				if by, ok := op.(map[string]any)["x-idempotent-by"].(string); ok && by != "" && strings.HasPrefix(p, "/v1/schemes/") {
					continue
				}
				found := false
				params, _ := op.(map[string]any)["parameters"].([]any)
				for _, prm := range params {
					pm := prm.(map[string]any)
					if ref, ok := pm["$ref"].(string); ok {
						r, _ := lookup(doc, ref)
						pm = r.(map[string]any)
					}
					if pm["name"] == "Idempotency-Key" && pm["in"] == "header" && pm["required"] == true {
						found = true
					}
				}
				if !found {
					t.Errorf("%s %s %s: no required Idempotency-Key header", s, strings.ToUpper(method), p)
				}
			}
		}
	}
}

var moneyField = regexp.MustCompile(`^(amount|fee|per_payment|per_day|value)$`)

func TestMoneyIsNeverANumber(t *testing.T) {
	for _, s := range specs {
		doc := load(t, s)
		walk(doc, "", func(p string, m map[string]any) {
			props, ok := m["properties"].(map[string]any)
			if !ok {
				return
			}
			for name, schema := range props {
				if !moneyField.MatchString(name) {
					continue
				}
				sm, _ := schema.(map[string]any)
				if ref, ok := sm["$ref"].(string); ok {
					if !strings.HasSuffix(ref, "/Amount") {
						t.Errorf("%s%s/%s: money must reference Amount, got %s", s, p, name, ref)
					}
					continue
				}
				if sm["type"] != "string" {
					t.Errorf("%s%s/%s: money must be a string, got %v", s, p, name, sm["type"])
				}
			}
		})
	}
}

// Face images, templates, embeddings and card numbers never reach a server (CLAUDE.md).
var forbidden = regexp.MustCompile(`(?i)^(face_?image|face_?template|template|selfie|embedding|photo|image|card_?number|pan|cvv|cvc|expiry_?date)$`)

func TestNoFaceOrCardFieldsAnywhere(t *testing.T) {
	check := func(file string, doc any) {
		walk(doc, "", func(p string, m map[string]any) {
			if props, ok := m["properties"].(map[string]any); ok {
				for name := range props {
					if forbidden.MatchString(name) {
						t.Errorf("%s%s: forbidden field %q", file, p, name)
					}
				}
			}
			if name, ok := m["name"].(string); ok && forbidden.MatchString(name) {
				t.Errorf("%s%s: forbidden field %q", file, p, name)
			}
		})
	}
	for _, s := range specs {
		check(s, load(t, s))
	}
	files, _ := filepath.Glob("events/*.avsc")
	files = append(files, "challenge.schema.json", "liveness-evidence.schema.json", "connector/instruction-claims.schema.json",
		"sdk-settings.schema.json")
	for _, f := range files {
		b, _ := os.ReadFile(f)
		var doc any
		if err := json.Unmarshal(b, &doc); err != nil {
			t.Fatalf("%s: %v", f, err)
		}
		check(f, doc)
		if fields, ok := doc.(map[string]any)["fields"].([]any); ok {
			for _, fl := range fields {
				if n := fl.(map[string]any)["name"].(string); forbidden.MatchString(n) {
					t.Errorf("%s: forbidden field %q", f, n)
				}
			}
		}
	}
}

// A pattern made for digits only, long enough for a card (13 to 19), may appear only in the PCI
// contract (ADR-0025). General identifiers that also allow letters are not flagged here: the
// edge's runtime check rejects card-like numbers in any field.
var cardLike = []string{"4111111111111111", "5555555555554444", "4000000000000000002"}

func TestCardDigitsOnlyInThePciContract(t *testing.T) {
	found := false
	for _, s := range specs {
		walk(load(t, s), "", func(p string, m map[string]any) {
			pat, ok := m["pattern"].(string)
			if !ok {
				return
			}
			re, err := regexp.Compile(pat)
			if err != nil {
				t.Errorf("%s%s: pattern %q: %v", s, p, pat, err)
				return
			}
			for _, n := range cardLike {
				withLetter := n[:len(n)-1] + "A"
				if re.MatchString(n) && !re.MatchString(withLetter) {
					if s != pciAcquiring {
						t.Errorf("%s%s: pattern %q admits a card-like number", s, p, pat)
					}
					found = true
				}
			}
		})
	}
	if !found {
		t.Error("the PCI contract should be the one place a token's digits appear; the check found none")
	}
}

func TestSharedSchemasAreIdentical(t *testing.T) {
	var docs []map[string]any
	for _, s := range specs {
		docs = append(docs, load(t, s))
	}
	for _, name := range []string{"Amount", "Currency", "Problem"} {
		first, _ := lookup(docs[0], "#/components/schemas/"+name)
		for i, d := range docs[1:] {
			other, found := lookup(d, "#/components/schemas/"+name)
			if !found && name != "Problem" { // every API has errors; not every API carries money
				continue
			}
			if !reflect.DeepEqual(first, other) {
				t.Errorf("schema %s differs between %s and %s", name, specs[0], specs[i+1])
			}
		}
	}
}

func compile(t *testing.T, file string) *jsonschema.Schema {
	t.Helper()
	c := jsonschema.NewCompiler()
	c.AssertFormat()
	s, err := c.Compile(file)
	if err != nil {
		t.Fatalf("%s: %v", file, err)
	}
	return s
}

func loadJSON(t *testing.T, file string) any {
	t.Helper()
	f, err := os.Open(file)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	v, err := jsonschema.UnmarshalJSON(f)
	if err != nil {
		t.Fatal(err)
	}
	return v
}

func TestChallengeSchema(t *testing.T) {
	s := compile(t, "challenge.schema.json")
	valid := loadJSON(t, "examples/challenge.valid.json")
	if err := s.Validate(valid); err != nil {
		t.Fatalf("valid example refused: %v", err)
	}
	mutations := map[string]func(m map[string]any){
		"amount as number":        func(m map[string]any) { m["amount"] = 87.5 },
		"amount without decimals": func(m map[string]any) { m["amount"] = "87" },
		"lowercase currency":      func(m map[string]any) { m["currency"] = "ils" },
		"short nonce":             func(m map[string]any) { m["nonce"] = "abc" },
		"missing terminal":        func(m map[string]any) { delete(m, "terminal_id") },
		"missing evidence hash":   func(m map[string]any) { delete(m, "liveness_evidence_sha256") },
		"extra face field":        func(m map[string]any) { m["face_template"] = "x" },
		"bad request id":          func(m map[string]any) { m["request_id"] = "pay_123" },
		"unknown version":         func(m map[string]any) { m["ver"] = 2 },
		"bad timestamp":           func(m map[string]any) { m["signed_at"] = "yesterday" },
	}
	for name, mutate := range mutations {
		b, _ := json.Marshal(valid)
		var m map[string]any
		_ = json.Unmarshal(b, &m)
		mutate(m)
		if err := s.Validate(m); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestSdkSettingsSchema(t *testing.T) {
	s := compile(t, "sdk-settings.schema.json")
	valid := loadJSON(t, "examples/sdk-settings.valid.json")
	if err := s.Validate(valid); err != nil {
		t.Fatalf("valid example refused: %v", err)
	}
	mutations := map[string]func(m map[string]any){
		"threshold as number":        func(m map[string]any) { m["face_check"].(map[string]any)["min_match"] = 0.9 },
		"threshold above one":        func(m map[string]any) { m["face_check"].(map[string]any)["min_match"] = "1.50" },
		"rollout above 100":          func(m map[string]any) { m["rollout_percent"] = 101 },
		"unknown fallback":           func(m map[string]any) { m["fallback"] = "skip_face_check" },
		"missing kill switch":        func(m map[string]any) { delete(m, "enabled") },
		"missing device policy":      func(m map[string]any) { delete(m, "device_policy") },
		"extra field":                func(m map[string]any) { m["pins"] = []string{"sha256/x"} },
		"cohort not a name":          func(m map[string]any) { m["cohorts"] = []string{"Staff Members"} },
		"cohort repeated":            func(m map[string]any) { m["cohorts"] = []string{"staff", "staff"} },
		"rollout version negative":   func(m map[string]any) { m["rollout_version"] = -1 },
		"rollout version not number": func(m map[string]any) { m["rollout_version"] = "3" },
		"too many cohorts": func(m map[string]any) {
			m["cohorts"] = []string{"c1a", "c2a", "c3a", "c4a", "c5a", "c6a", "c7a", "c8a", "c9a"}
		},
	}
	// Settings from a server that names no cohort stay valid (ADR-0058): the field is optional.
	b, _ := json.Marshal(valid)
	var older map[string]any
	_ = json.Unmarshal(b, &older)
	delete(older, "cohorts")
	delete(older, "rollout_version")
	if err := s.Validate(older); err != nil {
		t.Errorf("settings without cohorts or rollout_version refused: %v", err)
	}
	for name, mutate := range mutations {
		b, _ := json.Marshal(valid)
		var m map[string]any
		_ = json.Unmarshal(b, &m)
		mutate(m)
		if err := s.Validate(m); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

func TestLivenessEvidenceSchema(t *testing.T) {
	s := compile(t, "liveness-evidence.schema.json")
	valid := loadJSON(t, "examples/liveness-evidence.valid.json")
	if err := s.Validate(valid); err != nil {
		t.Fatalf("valid example refused: %v", err)
	}
	// IN-09 (ADR-0062): the settings version the phone applied is optional, so evidence from an
	// SDK that does not send it stays valid; when sent it is a whole number from 0.
	m := valid.(map[string]any)
	if _, ok := m["settings_version"]; !ok {
		t.Fatal("the example shows settings_version")
	}
	for _, bad := range []any{-1, "3", 1.5} {
		m["settings_version"] = bad
		if err := s.Validate(m); err == nil {
			t.Errorf("settings_version %v accepted", bad)
		}
	}
	delete(m, "settings_version")
	if err := s.Validate(m); err != nil {
		t.Errorf("evidence without settings_version refused: %v", err)
	}
}

func TestAvroSchemasParse(t *testing.T) {
	files, _ := filepath.Glob("events/*.avsc")
	if len(files) < 10 {
		t.Fatalf("expected at least ten event families, found %d", len(files))
	}
	for _, f := range files {
		b, _ := os.ReadFile(f)
		if _, err := avro.Parse(string(b)); err != nil {
			t.Errorf("%s: %v", f, err)
		}
	}
}

// Every event named in the BRD gateway contract has a schema.
func TestEveryBrdEventHasASchema(t *testing.T) {
	brd := []string{
		"payment.created", "face_check.started", "face_check.completed", "approval.signed", "risk.scored",
		"payment.held", "payment.hold_decided", "payment.submitted_to_bank", "bank.accepted", "bank.rejected",
		"iburaq.sent", "iburaq.accepted", "iburaq.rejected", "iburaq.status_unknown", "merchant.credited",
		"merchant.notified", "payment.final", "payment.blocked", "exception.raised", "exception.updated",
		"recall.requested", "recall.answered", "refund.created", "fraud.alert_raised", "fraud.case_updated",
		"integration.status_changed", "sdk.settings_applied",
	}
	have := map[string]bool{}
	files, _ := filepath.Glob("events/*.avsc")
	for _, f := range files {
		b, _ := os.ReadFile(f)
		var doc struct {
			Fields []struct {
				Name string `json:"name"`
				Type any    `json:"type"`
			} `json:"fields"`
		}
		_ = json.Unmarshal(b, &doc)
		for _, fl := range doc.Fields {
			if fl.Name != "type" {
				continue
			}
			for _, sym := range fl.Type.(map[string]any)["symbols"].([]any) {
				have[sym.(string)] = true
			}
		}
	}
	var missing []string
	for _, e := range brd {
		if !have[strings.ToUpper(strings.ReplaceAll(e, ".", "_"))] {
			missing = append(missing, e)
		}
	}
	sort.Strings(missing)
	if len(missing) > 0 {
		t.Fatalf("events without a schema: %v", missing)
	}
}

func TestInstructionClaimsSchema(t *testing.T) {
	s := compile(t, "connector/instruction-claims.schema.json")
	valid := loadJSON(t, "examples/instruction-claims.valid.json")
	if err := s.Validate(valid); err != nil {
		t.Fatalf("valid example refused: %v", err)
	}
	refund := func(m map[string]any) {
		m["payment_id"] = "rf_01JF8Q2K9D4X7M5N3P2R6S8T0A"
		m["original_end_to_end_id"] = "FPL20261209100000ABCDEFGHJKMNPQRS"
		for _, k := range []string{"fpid_bank_ref", "merchant_iban", "merchant_bic", "merchant_name", "step_up_confirmed"} {
			delete(m, k)
		}
	}
	inquiry := func(m map[string]any) {
		m["act"] = "inquire"
		m["idempotency_key"] = "inq-1-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"
		for _, k := range []string{"end_to_end_id", "amount", "currency", "fpid_bank_ref", "merchant_iban", "merchant_bic", "merchant_name", "step_up_confirmed"} {
			delete(m, k)
		}
	}
	mutate := func(fns ...func(map[string]any)) map[string]any {
		b, _ := json.Marshal(valid)
		var m map[string]any
		_ = json.Unmarshal(b, &m)
		for _, f := range fns {
			f(m)
		}
		return m
	}
	for name, m := range map[string]map[string]any{"a refund": mutate(refund), "an inquiry": mutate(inquiry)} {
		if err := s.Validate(m); err != nil {
			t.Errorf("%s refused: %v", name, err)
		}
	}
	bad := map[string]map[string]any{
		"amount as number":           mutate(func(m map[string]any) { m["amount"] = 87.5 }),
		"another issuer":             mutate(func(m map[string]any) { m["iss"] = "someone" }),
		"short jti":                  mutate(func(m map[string]any) { m["jti"] = "abc" }),
		"unknown act":                mutate(func(m map[string]any) { m["act"] = "transfer" }),
		"payment without account":    mutate(func(m map[string]any) { delete(m, "fpid_bank_ref") }),
		"IBAN for the payer":         mutate(func(m map[string]any) { m["debtor_iban"] = "PS92SBKA000000000000000000101" }),
		"face field":                 mutate(func(m map[string]any) { m["face_template"] = "x" }),
		"refund naming an account":   mutate(refund, func(m map[string]any) { m["merchant_iban"] = "PS92SBKA000000000000000000101" }),
		"refund with a payment id":   mutate(refund, func(m map[string]any) { m["payment_id"] = "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A" }),
		"inquiry carrying an amount": mutate(inquiry, func(m map[string]any) { m["amount"] = "1.00" }),
	}
	for name, m := range bad {
		if err := s.Validate(m); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

// RS-06 (ADR-0047): a recall names the payment's transfer and an ISO 20022 cancellation reason,
// and nothing that moves money or names an account.
func TestRS06RecallClaims(t *testing.T) {
	s := compile(t, "connector/instruction-claims.schema.json")
	recall := func(extra func(map[string]any)) map[string]any {
		m := map[string]any{
			"iss": "facepal", "aud": "sbka", "iat": 1797066000, "exp": 1797066300, "jti": "UmVjYWxsLWV4YW1wbGUtMDE",
			"act": "recall", "idempotency_key": "rcl-rc_01JF8Q2K9D4X7M5N3P2R6S8T0A", "payment_id": "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
			"original_end_to_end_id": "FPL20261209100000ABCDEFGHJKMNPQRS", "reason_code": "DUPL",
		}
		if extra != nil {
			extra(m)
		}
		return m
	}
	if err := s.Validate(recall(nil)); err != nil {
		t.Fatalf("a recall refused: %v", err)
	}
	bad := map[string]map[string]any{
		"recall without a reason":         recall(func(m map[string]any) { delete(m, "reason_code") }),
		"recall without the transfer":     recall(func(m map[string]any) { delete(m, "original_end_to_end_id") }),
		"recall with an unknown reason":   recall(func(m map[string]any) { m["reason_code"] = "OTHR" }),
		"recall carrying an amount":       recall(func(m map[string]any) { m["amount"] = "1.00" }),
		"recall naming the payer account": recall(func(m map[string]any) { m["fpid_bank_ref"] = "acct_tok_cus_002_1" }),
		"recall of a refund":              recall(func(m map[string]any) { m["payment_id"] = "rf_01JF8Q2K9D4X7M5N3P2R6S8T0A" }),
		"inquiry carrying a reason": recall(func(m map[string]any) {
			m["act"] = "inquire"
			delete(m, "original_end_to_end_id")
		}),
	}
	for name, m := range bad {
		if err := s.Validate(m); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}

// ADR-0062: the face check event names the rollout version the phone held, as an optional int,
// and stays readable both ways against the schema before the field (the registry's FULL rule).
func TestFaceCheckEventNamesTheSettingsVersion(t *testing.T) {
	b, err := os.ReadFile("events/face_check.avsc")
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if err := json.Unmarshal(b, &doc); err != nil {
		t.Fatal(err)
	}
	var kept []any
	found := false
	for _, f := range doc["fields"].([]any) {
		m := f.(map[string]any)
		if m["name"] != "settings_version" {
			kept = append(kept, f)
			continue
		}
		found = true
		if fmt.Sprint(m["type"]) != "[null int]" || m["default"] != nil {
			t.Errorf("settings_version must be [null, int] with default null, got %v default %v", m["type"], m["default"])
		}
	}
	if !found {
		t.Fatal("face_check.avsc has no settings_version")
	}
	doc["fields"] = kept
	before, _ := json.Marshal(doc)
	now, err := avro.Parse(string(b))
	if err != nil {
		t.Fatal(err)
	}
	old, err := avro.Parse(string(before))
	if err != nil {
		t.Fatal(err)
	}
	c := avro.NewSchemaCompatibility()
	if err := c.Compatible(now, old); err != nil {
		t.Errorf("the new schema cannot read events written before the field: %v", err)
	}
	if err := c.Compatible(old, now); err != nil {
		t.Errorf("readers on the old schema cannot read the new events: %v", err)
	}
}

// ADR-0063: exception events name the dispute's kind and outcome, readable on either schema.
func TestExceptionEventNamesTheDispute(t *testing.T) {
	b, err := os.ReadFile("events/exception.avsc")
	if err != nil {
		t.Fatal(err)
	}
	var doc map[string]any
	if err := json.Unmarshal(b, &doc); err != nil {
		t.Fatal(err)
	}
	var kept []any
	found := map[string]bool{}
	for _, f := range doc["fields"].([]any) {
		m := f.(map[string]any)
		name, _ := m["name"].(string)
		if name != "dispute_kind" && name != "dispute_outcome" {
			kept = append(kept, f)
			continue
		}
		found[name] = true
		if fmt.Sprint(m["type"]) != "[null string]" || m["default"] != nil {
			t.Errorf("%s must be [null, string] with default null, got %v default %v", name, m["type"], m["default"])
		}
	}
	if !found["dispute_kind"] || !found["dispute_outcome"] {
		t.Fatalf("exception.avsc lacks a dispute field: %v", found)
	}
	doc["fields"] = kept
	before, _ := json.Marshal(doc)
	now, err := avro.Parse(string(b))
	if err != nil {
		t.Fatal(err)
	}
	old, err := avro.Parse(string(before))
	if err != nil {
		t.Fatal(err)
	}
	c := avro.NewSchemaCompatibility()
	if err := c.Compatible(now, old); err != nil {
		t.Errorf("the new schema cannot read events written before the fields: %v", err)
	}
	if err := c.Compatible(old, now); err != nil {
		t.Errorf("readers on the old schema cannot read the new events: %v", err)
	}
}
