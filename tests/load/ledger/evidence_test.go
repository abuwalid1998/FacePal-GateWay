package main

import (
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"testing"
)

// The k6 summary carries setup()'s data unless in-stack-payments.sh strips it: the phones'
// private test keys, FPIDs and device IDs. Test keys are never committed (CLAUDE.md), so no file
// under docs/evidence may hold a private JWK member, an FPID, a device ID or an account token.
func TestEvidenceHoldsNoTestKeysOrPhoneIdentities(t *testing.T) {
	forbidden := regexp.MustCompile(`"d"\s*:\s*"[A-Za-z0-9_-]{40,}"|"priv"\s*:|\bfp_[0-9A-Z]{26}\b|\bdev_[0-9A-Z]{26}\b|acct_tok_`)
	root := filepath.Join("..", "..", "..", "docs", "evidence")
	err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		raw, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		if loc := forbidden.FindIndex(raw); loc != nil {
			t.Errorf("%s holds a test key or a phone's identity at byte %d", path, loc[0])
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}
