// Package config reads and checks the connector's configuration (connector.yaml), written by
// `facepal-connector install` and edited by the bank. Live mode is strict: HTTPS everywhere and a
// hardware token, never a software one.
package config

import (
	"bytes"
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"regexp"
	"strings"

	"gopkg.in/yaml.v3"
)

const (
	ModeSandbox = "sandbox"
	ModeLive    = "live"
)

// Gateways by mode; a bank never types FacePal's address.
var Gateways = map[string]string{
	ModeSandbox: "https://sandbox-api.facepal.example",
	ModeLive:    "https://api.facepal.example",
}

type Config struct {
	BankID string `yaml:"bank_id"`
	Mode   string `yaml:"mode"`

	Gateway struct {
		URL     string `yaml:"url"`      // results, enrolments and revocations go here over mutual TLS
		JWKSURL string `yaml:"jwks_url"` // FacePal's public keys
		Issuer  string `yaml:"issuer"`
		CAFile  string `yaml:"ca_file"` // trust for the gateway's certificate; empty: the system's roots
	} `yaml:"gateway"`

	Listen struct {
		Instructions string `yaml:"instructions"` // mutual TLS, FacePal's engine only
		Local        string `yaml:"local"`        // the bank's network: results from the orchestrator, enrolments
		Management   string `yaml:"management"`   // /healthz, /readyz
	} `yaml:"listen"`

	TLS struct {
		CertificateFile string   `yaml:"certificate_file"` // issued by FacePal for the HSM key (keygen prints the request)
		FacePalCAFile   string   `yaml:"facepal_ca_file"`  // verifies the engine's client certificate
		FacePalClients  []string `yaml:"facepal_clients"`  // accepted client certificate common names
	} `yaml:"tls"`

	HSM struct {
		Library    string `yaml:"library"`
		Slot       *uint  `yaml:"slot"`
		TokenLabel string `yaml:"token_label"`
		PinFile    string `yaml:"pin_file"`
		KeyLabel   string `yaml:"key_label"`
	} `yaml:"hsm"`

	Orchestrator struct {
		Adapter     string `yaml:"adapter"` // rest
		URL         string `yaml:"url"`
		CallbackURL string `yaml:"callback_url"` // where the orchestrator reports results: the local API
	} `yaml:"orchestrator"`

	DataDir string `yaml:"data_dir"`
}

var bankID = regexp.MustCompile(`^[a-z0-9-]{1,32}$`)

// Load reads path strictly: an unknown key is an error, not a silently ignored setting.
func Load(path string) (*Config, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var c Config
	dec := yaml.NewDecoder(bytes.NewReader(raw))
	dec.KnownFields(true)
	if err := dec.Decode(&c); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	c.Defaults()
	if err := c.Validate(); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	return &c, nil
}

// Defaults fills what the mode decides.
func (c *Config) Defaults() {
	if c.Gateway.URL == "" {
		c.Gateway.URL = Gateways[c.Mode]
	}
	if c.Gateway.JWKSURL == "" && c.Gateway.URL != "" {
		c.Gateway.JWKSURL = strings.TrimRight(c.Gateway.URL, "/") + "/.well-known/jwks.json"
	}
	if c.Gateway.Issuer == "" {
		c.Gateway.Issuer = "facepal"
	}
	if c.Listen.Instructions == "" {
		c.Listen.Instructions = ":8443"
	}
	if c.Listen.Local == "" {
		c.Listen.Local = "127.0.0.1:8080"
	}
	if c.Listen.Management == "" {
		c.Listen.Management = "127.0.0.1:9090"
	}
	if len(c.TLS.FacePalClients) == 0 {
		c.TLS.FacePalClients = []string{"transaction-engine.facepal.internal"}
	}
	if c.HSM.KeyLabel == "" {
		c.HSM.KeyLabel = "facepal-connector"
	}
	if c.Orchestrator.Adapter == "" {
		c.Orchestrator.Adapter = "rest"
	}
	if c.Orchestrator.CallbackURL == "" {
		c.Orchestrator.CallbackURL = "http://" + c.Listen.Local + "/local/v1/results"
	}
}

func (c *Config) Validate() error {
	var errs []error
	bad := func(format string, a ...any) { errs = append(errs, fmt.Errorf(format, a...)) }
	if !bankID.MatchString(c.BankID) {
		bad("bank_id must be the bank's FacePal tenant ID (lower case letters, digits, hyphens)")
	}
	if c.Mode != ModeSandbox && c.Mode != ModeLive {
		bad("mode must be sandbox or live")
	}
	live := c.Mode == ModeLive
	checkURL := func(name, raw string, httpsOnly bool) {
		u, err := url.Parse(raw)
		if err != nil || u.Host == "" || u.User != nil || (u.Scheme != "https" && (httpsOnly || u.Scheme != "http")) {
			if httpsOnly {
				bad("%s must be an https URL", name)
			} else {
				bad("%s must be an http(s) URL", name)
			}
		}
	}
	checkURL("gateway.url", c.Gateway.URL, true)
	checkURL("gateway.jwks_url", c.Gateway.JWKSURL, live)
	checkURL("orchestrator.url", c.Orchestrator.URL, live)
	checkURL("orchestrator.callback_url", c.Orchestrator.CallbackURL, false)
	if live && c.Gateway.URL != Gateways[ModeLive] {
		bad("live mode talks to %s only", Gateways[ModeLive])
	}
	for name, addr := range map[string]string{"listen.instructions": c.Listen.Instructions, "listen.local": c.Listen.Local,
		"listen.management": c.Listen.Management} {
		if _, _, err := net.SplitHostPort(addr); err != nil {
			bad("%s: %v", name, err)
		}
	}
	if c.Orchestrator.Adapter != "rest" {
		bad("orchestrator.adapter %q is not built into this connector (available: rest)", c.Orchestrator.Adapter)
	}
	if c.TLS.CertificateFile == "" || c.TLS.FacePalCAFile == "" {
		bad("tls.certificate_file and tls.facepal_ca_file are required")
	}
	if c.HSM.Library == "" || c.HSM.PinFile == "" || (c.HSM.Slot == nil && c.HSM.TokenLabel == "") {
		bad("hsm.library, hsm.pin_file and hsm.slot or hsm.token_label are required: keys come from the bank's HSM")
	}
	if live && strings.Contains(strings.ToLower(c.HSM.Library), "softhsm") {
		bad("live mode needs the bank's hardware security module, not SoftHSM")
	}
	if c.DataDir == "" {
		bad("data_dir is required")
	}
	return errors.Join(errs...)
}
