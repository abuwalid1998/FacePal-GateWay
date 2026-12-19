// Command asrunner lets a tool that cannot present a workload SVID (k6) call the cell's services
// in a local stack run (tests/e2e/run.sh with E2E_STACK_CMD, ADR-0052): each plain HTTP listener
// on 127.0.0.1 forwards to one service over workload TLS as the test caller e2e-runner, which
// reaches the paths contracts/callers.yaml lists and no others, and checks the service's ID.
//
//	asrunner <runner SVID dir> <servers> <listen addr>=<https base URL> ...
//
// <servers> is workloadtest.StackTransport's list: "127.0.0.1:8097=spiffe://...,...".
package main

import (
	"fmt"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/workload/workloadtest"
)

func main() {
	if err := run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "asrunner:", err)
		os.Exit(1)
	}
}

func run(args []string) error {
	if len(args) < 3 {
		return fmt.Errorf("usage: asrunner <runner SVID dir> <servers> <listen addr>=<https base URL> ...")
	}
	tr, err := workloadtest.StackTransport(args[0], args[1])
	if err != nil {
		return err
	}
	errs := make(chan error, len(args)-2)
	for _, a := range args[2:] {
		addr, raw, ok := strings.Cut(a, "=")
		u, err := url.Parse(raw)
		if !ok || err != nil || u.Scheme != "https" || !strings.HasPrefix(addr, "127.0.0.1:") {
			return fmt.Errorf("%q is not 127.0.0.1:<port>=https://...", a)
		}
		p := httputil.NewSingleHostReverseProxy(u)
		p.Transport = tr
		srv := &http.Server{Addr: addr, Handler: p, ReadHeaderTimeout: 5 * time.Second}
		go func() { errs <- srv.ListenAndServe() }()
	}
	return <-errs
}
