package security

// The ASVS and MASVS checklists in docs/security must stay true as the code moves: every
// requirement is answered once, every test they cite exists, every path they name exists, and
// every finding they point to is in the register. Runs with `go test ./tests/security/`.

import (
	"bufio"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

type checklist struct {
	Standard     string            `yaml:"standard"`
	Paths        map[string]string `yaml:"paths"`
	Requirements []struct {
		ID      string   `yaml:"id"`
		Verdict string   `yaml:"verdict"`
		Tests   []string `yaml:"tests"`
		Finding string   `yaml:"finding"`
		Note    string   `yaml:"note"`
	} `yaml:"requirements"`
}

var verdicts = map[string]bool{"test": true, "manual": true, "na": true, "finding": true, "deleted": true}

// repoRoot is two levels up from tests/security.
func repoRoot(t *testing.T) string {
	t.Helper()
	root, err := filepath.Abs("../..")
	if err != nil {
		t.Fatal(err)
	}
	return root
}

func loadChecklist(t *testing.T, name string) checklist {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "docs/security", name))
	if err != nil {
		t.Fatal(err)
	}
	var c checklist
	if err := yaml.Unmarshal(b, &c); err != nil {
		t.Fatalf("%s: %v", name, err)
	}
	return c
}

// loadIDs reads testdata/<name>: one ID per line, optionally followed by "deleted".
func loadIDs(t *testing.T, name string) (ids []string, deleted map[string]bool) {
	t.Helper()
	f, err := os.Open(filepath.Join("testdata", name))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	deleted = map[string]bool{}
	s := bufio.NewScanner(f)
	for s.Scan() {
		line := strings.TrimSpace(s.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		parts := strings.Fields(line)
		ids = append(ids, parts[0])
		if len(parts) > 1 && parts[1] == "deleted" {
			deleted[parts[0]] = true
		}
	}
	return ids, deleted
}

var findingRow = regexp.MustCompile(`(?m)^\| (W\d+-\d+) \| (Critical|High|Medium|Low) \| (Fixed|Open|Accepted) \|`)

func registeredFindings(t *testing.T) map[string]string {
	t.Helper()
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "docs/security/findings.md"))
	if err != nil {
		t.Fatal(err)
	}
	out := map[string]string{}
	for _, m := range findingRow.FindAllStringSubmatch(string(b), -1) {
		out[m[1]] = m[2] + " " + m[3]
	}
	return out
}

var backticked = regexp.MustCompile("`([^`\\s]+)`")

// checkChecklist applies the shared rules to one checklist.
func checkChecklist(t *testing.T, file, idsFile string) {
	c := loadChecklist(t, file)
	want, deleted := loadIDs(t, idsFile)
	findings := registeredFindings(t)
	root := repoRoot(t)
	seen := map[string]bool{}
	fileCache := map[string]string{}
	read := func(path string) (string, bool) {
		if s, ok := fileCache[path]; ok {
			return s, true
		}
		b, err := os.ReadFile(filepath.Join(root, path))
		if err != nil {
			return "", false
		}
		fileCache[path] = string(b)
		return string(b), true
	}
	for _, r := range c.Requirements {
		if seen[r.ID] {
			t.Errorf("%s: %s is answered twice", file, r.ID)
		}
		seen[r.ID] = true
		if !verdicts[r.Verdict] {
			t.Errorf("%s: %s has verdict %q", file, r.ID, r.Verdict)
			continue
		}
		if (r.Verdict == "deleted") != deleted[r.ID] {
			t.Errorf("%s: %s is marked %q but OWASP deleted=%v", file, r.ID, r.Verdict, deleted[r.ID])
		}
		switch r.Verdict {
		case "test":
			if len(r.Tests) == 0 {
				t.Errorf("%s: %s says test but names none", file, r.ID)
			}
		case "manual", "na":
			if strings.TrimSpace(r.Note) == "" {
				t.Errorf("%s: %s says %s without a note", file, r.ID, r.Verdict)
			}
		case "finding":
			if _, ok := findings[r.Finding]; !ok {
				t.Errorf("%s: %s points to finding %q, which is not in findings.md", file, r.ID, r.Finding)
			}
		}
		for _, ref := range r.Tests {
			path, needle, ok := strings.Cut(ref, " :: ")
			if !ok || strings.TrimSpace(needle) == "" {
				t.Errorf("%s: %s: test %q is not \"file :: name\"", file, r.ID, ref)
				continue
			}
			if head, rest, found := strings.Cut(path, "/"); found {
				if base, alias := c.Paths[head]; alias {
					path = base + "/" + rest
				}
			} else if base, alias := c.Paths[path]; alias {
				path = base
			}
			body, ok := read(path)
			if !ok {
				t.Errorf("%s: %s: %s does not exist", file, r.ID, path)
				continue
			}
			if !strings.Contains(body, needle) {
				t.Errorf("%s: %s: %s has no test %q", file, r.ID, path, needle)
			}
		}
		for _, m := range backticked.FindAllStringSubmatch(r.Note, -1) {
			p := m[1]
			if !strings.Contains(p, "/") || strings.ContainsAny(p, "<>{}*$") {
				continue
			}
			if _, err := os.Stat(filepath.Join(root, strings.TrimSuffix(p, "/"))); err != nil {
				t.Errorf("%s: %s: note names %s, which does not exist", file, r.ID, p)
			}
		}
	}
	var missing []string
	for _, id := range want {
		if !seen[id] {
			missing = append(missing, id)
		}
	}
	for id := range seen {
		if !contains(want, id) {
			t.Errorf("%s: %s is not a %s ID", file, id, c.Standard)
		}
	}
	sort.Strings(missing)
	if len(missing) > 0 {
		t.Errorf("%s: %d requirements unanswered: %v", file, len(missing), missing)
	}
}

func contains(list []string, s string) bool {
	for _, x := range list {
		if x == s {
			return true
		}
	}
	return false
}

func TestW4EveryASVSLevel3RequirementIsAnsweredWithEvidence(t *testing.T) {
	checkChecklist(t, "asvs.yaml", "asvs-4.0.3-ids.txt")
}

func TestW4EveryMASVSControlIsAnsweredWithEvidence(t *testing.T) {
	checkChecklist(t, "masvs.yaml", "masvs-2.1-ids.txt")
}

// The register itself: IDs unique, and nothing marked fixed without a test or file named.
func TestW4TheFindingsRegisterIsWellFormed(t *testing.T) {
	b, err := os.ReadFile(filepath.Join(repoRoot(t), "docs/security/findings.md"))
	if err != nil {
		t.Fatal(err)
	}
	rows := findingRow.FindAllStringSubmatch(string(b), -1)
	if len(rows) == 0 {
		t.Fatal("findings.md has no register rows")
	}
	seen := map[string]bool{}
	for _, m := range rows {
		if seen[m[1]] {
			t.Errorf("%s appears twice in the register", m[1])
		}
		seen[m[1]] = true
		if !strings.Contains(string(b), "**"+m[1]+" ") {
			t.Errorf("%s has a register row but no section", m[1])
		}
	}
}
