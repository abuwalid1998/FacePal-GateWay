package install

import (
	"bytes"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/abuwalid1998/facepal-gateway/connector/internal/config"
)

func sandbox(t *testing.T) Options {
	t.Helper()
	bin := filepath.Join(t.TempDir(), "facepal-connector")
	if err := os.WriteFile(bin, []byte("#!/bin/sh\necho connector\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	slot := uint(0)
	return Options{BankID: "sbka", Mode: config.ModeSandbox, HSMSlot: &slot, OrchestratorURL: "http://127.0.0.1:8085",
		Prefix: t.TempDir(), Binary: bin, Out: &bytes.Buffer{}}
}

func mode(t *testing.T, path string) os.FileMode {
	t.Helper()
	fi, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	return fi.Mode().Perm()
}

func TestASandboxInstallWritesAConfigurationTheConnectorAccepts(t *testing.T) {
	o := sandbox(t)
	p, err := Run(o)
	if err != nil {
		t.Fatal(err)
	}
	c, err := config.Load(p.Config)
	if err != nil {
		t.Fatalf("the connector refuses its own installer's configuration: %v", err)
	}
	if c.BankID != "sbka" || c.Gateway.URL != config.Gateways[config.ModeSandbox] || c.HSM.Library != defaultHSMLibrary[config.ModeSandbox] ||
		c.TLS.CertificateFile != p.Cert || c.HSM.PinFile != p.PinFile || c.DataDir != p.DataDir || *c.HSM.Slot != 0 {
		t.Fatalf("config: %+v", c)
	}
	for path, want := range map[string]os.FileMode{p.Bin: 0o755, p.Config: 0o640, p.DataDir: 0o700, p.ConfigDir: 0o750, p.Unit: 0o644} {
		if got := mode(t, path); got != want {
			t.Errorf("%s: mode %o, want %o", path, got, want)
		}
	}
	if raw, _ := os.ReadFile(p.Bin); !strings.Contains(string(raw), "echo connector") {
		t.Fatal("binary not installed")
	}
	unit, _ := os.ReadFile(p.Unit)
	for _, want := range []string{"ExecStart=" + p.Bin + " run --config " + p.Config, "ReadWritePaths=" + p.DataDir,
		"ProtectSystem=strict", "NoNewPrivileges=yes"} {
		if !strings.Contains(string(unit), want) {
			t.Errorf("unit lacks %q", want)
		}
	}
	if strings.Contains(string(unit), "User=") {
		t.Error("a packaging install (prefix not /) must not name a system user")
	}
	if out := o.Out.(*bytes.Buffer).String(); !strings.Contains(out, "keygen --config "+p.Config) {
		t.Fatalf("next steps: %s", out)
	}
}

func TestTheInstallerDoesNotOverwriteABanksConfiguration(t *testing.T) {
	o := sandbox(t)
	p, err := Run(o)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(p.Config, []byte("# edited by the bank\n"), 0o640); err != nil {
		t.Fatal(err)
	}
	if _, err := Run(o); err == nil || !strings.Contains(err.Error(), "--force") {
		t.Fatalf("want a refusal, got %v", err)
	}
	if raw, _ := os.ReadFile(p.Config); string(raw) != "# edited by the bank\n" {
		t.Fatal("configuration overwritten")
	}
	o.Force = true
	if _, err := Run(o); err != nil {
		t.Fatal(err)
	}
}

func TestLiveModeRefusesWhatOnlyASandboxMayUse(t *testing.T) {
	for name, tc := range map[string]struct {
		edit func(*Options)
		want string
	}{
		"no HSM library": {func(o *Options) {}, "--hsm-library is required"},
		"SoftHSM":        {func(o *Options) { o.HSMLibrary = "/usr/lib/softhsm/libsofthsm2.so" }, "not SoftHSM"},
		"plain http":     {func(o *Options) { o.HSMLibrary = "/opt/hsm/lib.so" }, "orchestrator.url must be an https URL"},
		"another gateway": {func(o *Options) {
			o.HSMLibrary, o.OrchestratorURL, o.GatewayURL = "/opt/hsm/lib.so", "https://core.bank", "https://x.example"
		}, "live mode talks to"},
		"no slot or label": {func(o *Options) {
			o.HSMLibrary, o.OrchestratorURL, o.HSMSlot = "/opt/hsm/lib.so", "https://core.bank", nil
		}, "hsm.slot or hsm.token_label"},
	} {
		t.Run(name, func(t *testing.T) {
			o := sandbox(t)
			o.Mode = config.ModeLive
			tc.edit(&o)
			p, err := Run(o)
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("want %q, got %v", tc.want, err)
			}
			if _, err := os.Stat(p.Bin); !os.IsNotExist(err) {
				t.Fatal("a refused install wrote files")
			}
		})
	}
}

func TestALiveInstallWithTheBanksHSM(t *testing.T) {
	o := sandbox(t)
	o.Mode, o.HSMLibrary, o.OrchestratorURL, o.HSMSlot, o.HSMTokenLabel = config.ModeLive, "/opt/hsm/lib.so", "https://core.bank.example", nil, "payments"
	p, err := Run(o)
	if err != nil {
		t.Fatal(err)
	}
	c, err := config.Load(p.Config)
	if err != nil || c.Gateway.URL != config.Gateways[config.ModeLive] || c.HSM.TokenLabel != "payments" {
		t.Fatalf("%+v %v", c, err)
	}
}

func TestBadBankIDsAreRefused(t *testing.T) {
	for _, id := range []string{"", "SBKA", "../etc", "sbka;rm"} {
		o := sandbox(t)
		o.BankID = id
		if _, err := Run(o); err == nil {
			t.Errorf("%q accepted", id)
		}
	}
}

func TestAnInstallCanTurnOnReconciliation(t *testing.T) {
	o := sandbox(t)
	o.ReconciliationBIC, o.IburaqDir = "SBKAPS22", "/var/spool/iburaq"
	p, err := Run(o)
	if err != nil {
		t.Fatal(err)
	}
	c, err := config.Load(p.Config)
	if err != nil || !c.Reconciliation.Enabled() || c.Reconciliation.IburaqDir != "/var/spool/iburaq" || c.Reconciliation.DailyAt != "02:00" {
		t.Fatalf("%+v %v", c.Reconciliation, err)
	}
	o.Force, o.ReconciliationBIC = true, "not a bic"
	if _, err := Run(o); err == nil || !strings.Contains(err.Error(), "reconciliation.bic") {
		t.Fatalf("a bad BIC: %v", err)
	}
}
