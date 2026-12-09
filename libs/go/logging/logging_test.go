package logging

import (
	"bytes"
	"context"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"testing"
)

func TestMasksFieldsAndPatterns(t *testing.T) {
	var buf bytes.Buffer
	log := New(&buf, "test")
	ctx := WithTrace(context.Background(), "4bf92f3577b34da6a3ce929d0e0e4736")
	log.InfoContext(ctx, "card 4111111111111111 seen", "signature", "abc", "amount", "87.50",
		"note", "eyJhbGciOiJFUzI1NiJ9.eyJhIjoxfQ.c2lnbmF0dXJl")
	out := buf.String()
	for _, leak := range []string{"4111111111111111", `"abc"`, "eyJhbGciOiJFUzI1NiJ9"} {
		if strings.Contains(out, leak) {
			t.Fatalf("leaked %s in %s", leak, out)
		}
	}
	if !strings.Contains(out, `"amount":"87.50"`) || !strings.Contains(out, "4bf92f3577b34da6a3ce929d0e0e4736") {
		t.Fatalf("missing expected content: %s", out)
	}
}

func TestMaskListMatchesPlatformFile(t *testing.T) {
	root, _ := filepath.Abs(".")
	for !fileExists(filepath.Join(root, "platform/logging/mask.yaml")) {
		parent := filepath.Dir(root)
		if parent == root {
			t.Fatal("repository root not found")
		}
		root = parent
	}
	data, _ := os.ReadFile(filepath.Join(root, "platform/logging/mask.yaml"))
	var fields, patterns []string
	pat := regexp.MustCompile(`^  [a-z_]+: "(.*)"$`)
	for _, line := range strings.Split(string(data), "\n") {
		if strings.HasPrefix(line, "  - ") {
			fields = append(fields, strings.TrimSpace(strings.TrimPrefix(line, "  - ")))
		} else if m := pat.FindStringSubmatch(line); m != nil {
			patterns = append(patterns, strings.ReplaceAll(m[1], `\\`, `\`))
		}
	}
	if strings.Join(fields, ",") != strings.Join(MaskedFields, ",") {
		t.Fatalf("fields differ from mask.yaml:\n%v\n%v", fields, MaskedFields)
	}
	if strings.Join(patterns, ",") != strings.Join(MaskedPatterns, ",") {
		t.Fatalf("patterns differ from mask.yaml:\n%v\n%v", patterns, MaskedPatterns)
	}
}

func fileExists(p string) bool { _, err := os.Stat(p); return err == nil }
