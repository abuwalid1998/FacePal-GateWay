package main

import (
	"bytes"
	"encoding/json"
	"flag"
	"fmt"
	"net/http"
	"os"

	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

// every returns every n-th of the run's load payers, customers first..first+count-1.
func every(people []seed.Customer, first, count, n int) []seed.Customer {
	var out []seed.Customer
	for i := first - 1; i < first-1+count && i < len(people); i += n {
		out = append(out, people[i])
	}
	return out
}

// arm sets an iBURAQ simulator scenario (e.g. drop-accept) for every n-th load payer's account,
// so their next payments go UNKNOWN and must be resolved by status inquiry (the chaos drill). It
// prints only how many it armed: no account reference leaves the command.
func arm(args []string) {
	fs := flag.NewFlagSet("arm", flag.ExitOnError)
	root := fs.String("root", ".", "repository root (sim/seed/data/)")
	iburaq := fs.String("iburaq", "http://127.0.0.1:8092", "iBURAQ simulator URL")
	payerBank := fs.String("payer-bank", "sbkb", "LOAD_BANK given to the bank simulator")
	first := fs.Int("first", 1, "the run's first load customer")
	count := fs.Int("customers", 0, "how many load customers the run uses")
	n := fs.Int("every", 10, "arm every n-th payer")
	scenario := fs.String("scenario", "drop-accept", "iBURAQ scenario")
	times := fs.Int("times", 1, "payments per payer it applies to")
	_ = fs.Parse(args)
	d, err := seed.Load(*root)
	if err != nil {
		fail(err)
	}
	people, err := d.LoadPopulation(*payerBank, *first-1+*count)
	if err != nil {
		fail(err)
	}
	armed := 0
	for _, c := range every(people, *first, *count, *n) {
		for _, a := range c.Accounts {
			body, _ := json.Marshal(map[string]any{"key": a.IBAN, "scenario": *scenario, "times": *times})
			resp, err := http.Post(*iburaq+"/admin/scenarios", "application/json", bytes.NewReader(body))
			if err != nil {
				fail(err)
			}
			_ = resp.Body.Close()
			if resp.StatusCode != http.StatusNoContent {
				fail(fmt.Errorf("arming a scenario: %s", resp.Status))
			}
			armed++
		}
	}
	fmt.Fprintf(os.Stdout, "armed %s for %d accounts\n", *scenario, armed)
}
