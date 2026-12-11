package config

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const sandbox = `
bank_id: sbka
mode: sandbox
tls: { certificate_file: /etc/c/connector.crt, facepal_ca_file: /etc/c/facepal-ca.crt }
hsm: { library: /usr/lib/softhsm/libsofthsm2.so, slot: 3, pin_file: /etc/c/hsm-pin }
orchestrator: { url: "http://bank-sim:8091" }
data_dir: /var/lib/facepal-connector
`

func write(t *testing.T, body string) string {
	p := filepath.Join(t.TempDir(), "connector.yaml")
	if err := os.WriteFile(p, []byte(body), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestSandboxDefaultsComeFromTheMode(t *testing.T) {
	c, err := Load(write(t, sandbox))
	if err != nil {
		t.Fatal(err)
	}
	if c.Gateway.URL != "https://sandbox-api.facepal.example" || c.Gateway.JWKSURL != "https://sandbox-api.facepal.example/.well-known/jwks.json" ||
		c.Orchestrator.CallbackURL != "http://127.0.0.1:8080/local/v1/results" || *c.HSM.Slot != 3 || c.HSM.KeyLabel != "facepal-connector" {
		t.Fatalf("%+v", c)
	}
}

func TestLiveModeIsStrict(t *testing.T) {
	live := strings.Replace(sandbox, "mode: sandbox", "mode: live", 1)
	_, err := Load(write(t, live))
	if err == nil {
		t.Fatal("live with SoftHSM and an http orchestrator was accepted")
	}
	for _, want := range []string{"orchestrator.url must be an https URL", "not SoftHSM"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("missing %q in %v", want, err)
		}
	}
	ok := strings.NewReplacer("http://bank-sim:8091", "https://payments.internal.bank/api",
		"/usr/lib/softhsm/libsofthsm2.so", "/opt/hsm/lib/libpkcs11.so").Replace(live)
	c, err := Load(write(t, ok))
	if err != nil || c.Gateway.URL != "https://api.facepal.example" {
		t.Fatalf("a good live configuration: %v", err)
	}
	if _, err := Load(write(t, ok+"gateway: { url: https://evil.example }\n")); err == nil {
		t.Fatal("live mode accepted another gateway")
	}
}

func TestUnknownKeysAndMissingKeysAreErrors(t *testing.T) {
	if _, err := Load(write(t, sandbox+"hsm_pin: 1234\n")); err == nil {
		t.Fatal("an unknown key was ignored")
	}
	if _, err := Load(write(t, strings.Replace(sandbox, "slot: 3, ", "", 1))); err == nil {
		t.Fatal("no slot and no token label")
	}
	if _, err := Load(write(t, strings.Replace(sandbox, "bank_id: sbka", "bank_id: BANK PS", 1))); err == nil {
		t.Fatal("a bad bank ID")
	}
}

func TestReconciliationIsOffUntilTheBankNamesItsBIC(t *testing.T) {
	c, err := Load(write(t, sandbox))
	if err != nil || c.Reconciliation.Enabled() {
		t.Fatalf("on without a BIC: %v", err)
	}
	c, err = Load(write(t, sandbox+"reconciliation: { bic: SBKAPS22, iburaq_dir: /var/spool/iburaq }\n"))
	if err != nil || !c.Reconciliation.Enabled() || c.Reconciliation.DailyAt != "02:00" || c.Reconciliation.TimeZone != "UTC" {
		t.Fatalf("%+v %v", c.Reconciliation, err)
	}
	for bad, want := range map[string]string{
		"{ bic: sbka }":                                   "reconciliation.bic",
		"{ bic: SBKAPS22, iburaq_dir: spool }":            "reconciliation.iburaq_dir",
		"{ bic: SBKAPS22, daily_at: '25:00' }":            "reconciliation.daily_at",
		"{ bic: SBKAPS22, time_zone: Mars/Olympus_Mons }": "reconciliation.time_zone",
		"{ iburaq_dir: /var/spool/iburaq }":               "reconciliation.bic",
	} {
		if _, err := Load(write(t, sandbox+"reconciliation: "+bad+"\n")); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("%s: %v, want %q", bad, err, want)
		}
	}
}
