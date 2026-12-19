// Command svids issues the end-to-end run's workload identities (make e2e, ADR-0052): a
// throwaway SPIFFE CA for facepal.local and one X509-SVID per workload, each in its own
// directory as the SPIFFE CSI driver would mount it (svid.pem, svid_key.pem, bundle.pem).
//
//	svids <out dir> <name>=<SPIFFE ID> ...
//
// The CA key lives only in this process; nothing is written outside <out dir>/<name>.
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload"
	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "svids:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if len(args) < 2 {
		return fmt.Errorf("usage: svids <out dir> <name>=<SPIFFE ID> ...")
	}
	ca, err := workloadtest.NewCA(workload.LocalTrustDomain)
	if err != nil {
		return err
	}
	for _, a := range args[1:] {
		name, id, ok := strings.Cut(a, "=")
		if _, valid := workload.ParseID(id); !ok || !valid || strings.ContainsAny(name, "/.") {
			return fmt.Errorf("%q is not <name>=<SPIFFE ID>", a)
		}
		svid, err := ca.IssueFor(id, 12*time.Hour) // long load runs outlive an hour
		if err != nil {
			return err
		}
		dir := filepath.Join(args[0], name)
		if err := os.MkdirAll(dir, 0o700); err != nil {
			return err
		}
		if err := ca.Write(dir, svid); err != nil {
			return err
		}
	}
	return nil
}
