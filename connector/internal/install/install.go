// Package install puts the connector on a bank's server (O.5): the binary under
// <prefix>/opt/facepal-connector, its configuration under <prefix>/etc/facepal-connector, a
// private data directory and a hardened systemd unit. It never writes a key or a PIN: the key is
// made in the bank's HSM by `facepal-connector keygen`, and the PIN file is the bank's to place.
package install

import (
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/abuwalid1998/facepal-gateway/connector/internal/config"
)

type Options struct {
	BankID          string
	Mode            string
	HSMSlot         *uint
	HSMTokenLabel   string
	HSMLibrary      string
	KeyLabel        string
	OrchestratorURL string
	// Optional; the mode decides the gateway.
	GatewayURL, JWKSURL, GatewayCAFile string
	ListenInstructions, ListenLocal    string
	ListenManagement                   string
	FacePalClients                     []string
	// Optional (ADR-0035): the bank's BIC turns reconciliation forwarding on; IburaqDir is where
	// the bank's file transfer leaves iBURAQ's file.
	ReconciliationBIC, IburaqDir string
	Prefix                       string // "/" on a real server
	Force                        bool   // replace an existing configuration
	Binary                       string // the executable to install (default: this one)
	Out                          io.Writer
}

// Paths of an installation under a prefix.
type Paths struct {
	Bin, ConfigDir, Config, DataDir, Unit, Cert, FacePalCA, PinFile string
}

func PathsFor(prefix string) Paths {
	j := func(p ...string) string { return filepath.Join(append([]string{prefix}, p...)...) }
	return Paths{
		Bin:       j("opt", "facepal-connector", "bin", "facepal-connector"),
		ConfigDir: j("etc", "facepal-connector"),
		Config:    j("etc", "facepal-connector", "connector.yaml"),
		DataDir:   j("var", "lib", "facepal-connector"),
		Unit:      j("etc", "systemd", "system", "facepal-connector.service"),
		Cert:      j("etc", "facepal-connector", "connector.crt"),
		FacePalCA: j("etc", "facepal-connector", "facepal-ca.crt"),
		PinFile:   j("etc", "facepal-connector", "hsm-pin"),
	}
}

const serviceUser = "facepal-connector"

var defaultHSMLibrary = map[string]string{config.ModeSandbox: "/usr/lib/softhsm/libsofthsm2.so"}

// Run installs. It checks everything before writing anything.
func Run(o Options) (Paths, error) {
	if runtime.GOOS != "linux" {
		return Paths{}, errors.New("the connector installs on Linux")
	}
	if o.Prefix == "" {
		o.Prefix = "/"
	}
	if o.Out == nil {
		o.Out = io.Discard
	}
	p := PathsFor(o.Prefix)
	if o.HSMLibrary == "" {
		o.HSMLibrary = defaultHSMLibrary[o.Mode]
		if o.HSMLibrary == "" {
			return p, errors.New("--hsm-library is required in live mode: the bank's HSM vendor module")
		}
	}
	c := &config.Config{BankID: o.BankID, Mode: o.Mode, DataDir: p.DataDir}
	c.Gateway.URL, c.Gateway.JWKSURL, c.Gateway.CAFile = o.GatewayURL, o.JWKSURL, o.GatewayCAFile
	c.Listen.Instructions, c.Listen.Local, c.Listen.Management = o.ListenInstructions, o.ListenLocal, o.ListenManagement
	c.TLS.CertificateFile, c.TLS.FacePalCAFile, c.TLS.FacePalClients = p.Cert, p.FacePalCA, o.FacePalClients
	c.HSM.Library, c.HSM.Slot, c.HSM.TokenLabel, c.HSM.PinFile, c.HSM.KeyLabel = o.HSMLibrary, o.HSMSlot, o.HSMTokenLabel, p.PinFile, o.KeyLabel
	c.Orchestrator.URL = o.OrchestratorURL
	c.Reconciliation.BIC, c.Reconciliation.IburaqDir = o.ReconciliationBIC, o.IburaqDir
	c.Defaults()
	if err := c.Validate(); err != nil {
		return p, err
	}
	if _, err := os.Stat(p.Config); err == nil && !o.Force {
		return p, fmt.Errorf("%s exists; the bank may have edited it (use --force to replace it)", p.Config)
	}
	bin := o.Binary
	if bin == "" {
		exe, err := os.Executable()
		if err != nil {
			return p, err
		}
		bin = exe
	}

	if err := os.MkdirAll(filepath.Dir(p.Bin), 0o755); err != nil {
		return p, err
	}
	if err := copyFile(bin, p.Bin, 0o755); err != nil {
		return p, fmt.Errorf("install binary: %w", err)
	}
	if err := os.MkdirAll(p.ConfigDir, 0o750); err != nil {
		return p, err
	}
	raw, err := yaml.Marshal(c)
	if err != nil {
		return p, err
	}
	header := "# FacePal bank connector (" + o.Mode + "), written by `facepal-connector install`.\n" +
		"# Edit with care: `facepal-connector run` refuses unknown keys. Reference: connector/README.md\n"
	if err := os.WriteFile(p.Config, append([]byte(header), raw...), 0o640); err != nil {
		return p, err
	}
	if err := os.MkdirAll(p.DataDir, 0o700); err != nil {
		return p, err
	}
	if err := os.Chmod(p.DataDir, 0o700); err != nil {
		return p, err
	}
	if err := os.MkdirAll(filepath.Dir(p.Unit), 0o755); err != nil {
		return p, err
	}
	if err := os.WriteFile(p.Unit, []byte(Unit(p, o.Prefix == "/")), 0o644); err != nil {
		return p, err
	}
	if o.Prefix == "/" && os.Geteuid() == 0 {
		if err := ensureUser(p); err != nil {
			return p, err
		}
	}
	_, _ = fmt.Fprintf(o.Out, `FacePal connector installed (%s mode) for bank %s.

  binary   %s
  config   %s
  data     %s
  service  %s

Next:
  1. Place the HSM user PIN in %s (owner %s, mode 0400).
  2. Make the key in the HSM and print the certificate request:
       %s keygen --config %s
  3. Send the request to FacePal; put the certificate FacePal returns in %s and
     FacePal's connector CA in %s.
  4. systemctl enable --now facepal-connector
`, o.Mode, o.BankID, p.Bin, p.Config, p.DataDir, p.Unit, p.PinFile, serviceUser, p.Bin, p.Config, p.Cert, p.FacePalCA)
	return p, nil
}

// Unit is the systemd unit: an unprivileged user, a read-only system, the data directory the
// only writable place, no new privileges.
func Unit(p Paths, systemUser bool) string {
	userLines := ""
	if systemUser {
		userLines = "User=" + serviceUser + "\nGroup=" + serviceUser + "\n"
	}
	return `[Unit]
Description=FacePal bank connector
Documentation=https://docs.facepal.example/connector
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStart=` + p.Bin + ` run --config ` + p.Config + `
` + userLines + `Restart=on-failure
RestartSec=2
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectControlGroups=yes
RestrictSUIDSGID=yes
LockPersonality=yes
ReadWritePaths=` + p.DataDir + `
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
AmbientCapabilities=CAP_NET_BIND_SERVICE
UMask=0077

[Install]
WantedBy=multi-user.target
`
}

var userName = regexp.MustCompile(`^[a-z_][a-z0-9_-]*$`)

func ensureUser(p Paths) error {
	if _, err := user.Lookup(serviceUser); err != nil {
		if !userName.MatchString(serviceUser) {
			return errors.New("bad user name")
		}
		if out, err := exec.Command("useradd", "--system", "--no-create-home", "--shell", "/usr/sbin/nologin", serviceUser).CombinedOutput(); err != nil {
			return fmt.Errorf("useradd: %v: %s", err, strings.TrimSpace(string(out)))
		}
	}
	u, err := user.Lookup(serviceUser)
	if err != nil {
		return err
	}
	var uid, gid int
	_, _ = fmt.Sscan(u.Uid, &uid)
	_, _ = fmt.Sscan(u.Gid, &gid)
	// The service owns its data; it may read its configuration but never change it.
	if err := os.Chown(p.DataDir, uid, gid); err != nil {
		return err
	}
	if err := os.Chown(p.ConfigDir, 0, gid); err != nil {
		return err
	}
	return os.Chown(p.Config, 0, gid)
}

func copyFile(src, dst string, mode os.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer func() { _ = in.Close() }()
	tmp := dst + ".new"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		_ = out.Close()
		return err
	}
	if err := out.Close(); err != nil {
		return err
	}
	return os.Rename(tmp, dst) // atomic: a running connector keeps its old binary until restarted
}
