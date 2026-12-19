//go:build e2e

package e2e

import (
	"bufio"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/checkout-shop/shop"
)

// Stage Q's proof (docs/stages/Q.md, Q.4): a test terminal and a test website each complete a
// sandbox payment with the simulated bank app. Both use the Sandbox Bookshop (mer_004, Bank A),
// so the merchant checkout test's webhook endpoint for mer_001 stays as it is.
const (
	shopMerchant  = "mer_004"
	shopClient    = "mer.sbka.mer_004"
	tillTerminal  = "term_004_01"
	webTerminal   = "term_004_02"
	tillSubject   = "CN=term_004_01.mer_004.sbka.sandbox.facepal.test"
	linkHostSBX   = "pay.sandbox.facepal.example"
	requestPrefix = "/r/"
)

// requestFromLink takes the request ID out of a signed link, checking it is a sandbox link.
func requestFromLink(t *testing.T, link string) string {
	t.Helper()
	u, err := url.Parse(link)
	if err != nil || u.Scheme != "https" || u.Host != linkHostSBX || !strings.HasPrefix(u.Path, requestPrefix) || u.Query().Get("sig") == "" {
		t.Fatalf("not a signed sandbox link: %q", link)
	}
	return strings.TrimPrefix(u.Path, requestPrefix)
}

func TestTestTerminalSandboxPayment(t *testing.T) {
	bin := os.Getenv("E2E_TEST_TERMINAL")
	if bin == "" {
		t.Skip("E2E_TEST_TERMINAL is not set (tests/e2e/run.sh builds pos/test-terminal)")
	}
	call(t, "POST", merchantAPIURL+"/internal/v1/sandbox/terminals/"+tillTerminal+"/certificates", "",
		map[string]any{"subject": tillSubject}, 201, nil)
	ph := newPhone(t)
	ph.enrol()

	terminal := func(args ...string) *exec.Cmd {
		cmd := exec.Command(bin, args...)
		cmd.Env = append(os.Environ(),
			"POS_MERCHANT_API="+localCell(t), "POS_TERMINAL_ID="+tillTerminal,
			"POS_LOCAL_TENANT="+merchantBank, "POS_LOCAL_SUBJECT="+tillSubject,
			"POS_SHOP_NAME=Sandbox Bookshop Bethlehem", "POS_LINK_HOSTS="+linkHostSBX)
		cmd.Stderr = os.Stderr
		return cmd
	}
	// events runs the terminal and hands each JSON event to on, in this goroutine.
	events := func(cmd *exec.Cmd, on func(map[string]string)) {
		lines := make(chan string)
		go readLines(t, cmd, lines)
		deadline := time.After(3 * time.Minute)
		for {
			select {
			case line, ok := <-lines:
				if !ok {
					if err := cmd.Wait(); err != nil {
						t.Fatalf("test terminal: %v", err)
					}
					return
				}
				var e map[string]string
				if json.Unmarshal([]byte(line), &e) == nil {
					on(e)
				}
			case <-deadline:
				_ = cmd.Process.Kill()
				t.Fatal("the test terminal did not finish")
			}
		}
	}

	var presented, tapped, result, slip map[string]string
	events(terminal("sale", "--amount", "23.40", "--order", "till-e2e-1"), func(e map[string]string) {
		switch e["event"] {
		case "presented":
			presented = e
		case "tapped":
			// The link as a phone reads it from the terminal's tag, with Type 4 commands.
			tapped = e
			ph.approve(requestFromLink(t, e["link"]), 202)
		case "result":
			result = e
		case "slip":
			slip = e
		}
	})
	if presented == nil || tapped == nil || tapped["link"] != presented["link"] {
		t.Fatalf("presented %v, tapped %v", presented, tapped)
	}
	if result["outcome"] != "APPROVED" || result["payment_id"] != presented["payment_id"] {
		t.Fatalf("result %v", result)
	}
	paymentID := result["payment_id"]
	for _, want := range []string{"Sandbox Bookshop Bethlehem", "ILS 23.40", "Approved", paymentID, "till-e2e-1"} {
		if !strings.Contains(slip["text"], want) {
			t.Fatalf("slip without %q:\n%s", want, slip["text"])
		}
	}
	for _, never := range []string{payerIBAN, payerToken, payerCustomer} {
		if strings.Contains(slip["text"], never) {
			t.Fatalf("slip shows %q", never)
		}
	}
	waitFor(t, paymentID, "CREDITED", 60*time.Second)
	t.Logf("stage Q: test terminal %s approved %s, slip printed", tillTerminal, paymentID)

	var refund map[string]string
	events(terminal("refund", "--payment", paymentID, "--amount", "23.40", "--reason", "returned at the till"), func(e map[string]string) {
		if e["event"] == "refund" {
			refund = e
		}
	})
	if refund["status"] != "PENDING" || refund["payment_id"] != paymentID {
		t.Fatalf("refund %v", refund)
	}
	waitFor(t, paymentID, "REFUNDED", 60*time.Second)
}

func TestTestWebsiteSandboxPayment(t *testing.T) {
	dist := os.Getenv("E2E_CHECKOUT_DIR")
	if dist == "" {
		t.Skip("E2E_CHECKOUT_DIR is not set (tests/e2e/run.sh builds web/checkout when npm is there)")
	}
	js, err := os.ReadFile(filepath.Join(dist, "dist", "checkout.js"))
	if err != nil {
		t.Fatal(err)
	}
	sri, _ := os.ReadFile(filepath.Join(dist, "dist", "checkout.js.sri"))
	s := shop.New(shop.Config{
		Merchant:    &shop.Merchant{Base: merchantAPIURL, Auth: shop.LocalCell{Tenant: merchantBank, Client: shopClient}, HTTP: stack},
		TerminalID:  webTerminal,
		CheckoutJS:  js,
		Integrity:   strings.TrimSpace(string(sri)),
		Version:     "1.0.0",
		Environment: "sandbox",
		Price:       "120.00",
		Currency:    "ILS",
	})
	var credited atomic.Int32
	h := s.Handler()
	site := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/hooks" {
			defer credited.Add(1)
		}
		h.ServeHTTP(w, r)
	}))
	defer site.Close()

	var issued struct {
		ClientID      string `json:"client_id"`
		WebhookSecret string `json:"webhook_secret"`
	}
	call(t, "POST", merchantAPIURL+"/internal/v1/sandbox/merchants/"+shopMerchant+"/keys", "",
		map[string]any{"webhook_url": site.URL + "/hooks"}, 201, &issued)
	if issued.ClientID != shopClient {
		t.Fatalf("sandbox keys for %s", issued.ClientID)
	}
	s.SetWebhookSecret(issued.WebhookSecret)

	ph := newPhone(t)
	ph.enrol()

	cmd := exec.Command("node", "test/e2e-shop.mjs", site.URL)
	cmd.Dir = dist
	lines := make(chan string)
	go readLines(t, cmd, lines)
	paid := false
	deadline := time.After(3 * time.Minute)
	for done := false; !done; {
		select {
		case line, ok := <-lines:
			switch {
			case !ok:
				done = true
			case strings.HasPrefix(line, "LINK "):
				// The shopper's phone scanned the QR off the computer's screen.
				ph.approve(requestFromLink(t, strings.TrimPrefix(line, "LINK ")), 202)
			case line == "PAID":
				paid = true
			}
		case <-deadline:
			_ = cmd.Process.Kill()
			t.Fatal("the test website did not finish")
		}
	}
	if err := cmd.Wait(); err != nil || !paid {
		t.Fatalf("the shop page did not show the order paid (err %v)", err)
	}
	if credited.Load() == 0 {
		t.Fatal("the order was marked paid without a webhook")
	}
	t.Logf("stage Q: test website paid through checkout.js; order confirmed by signed webhook")
}

// readLines starts cmd and sends its stdout lines on out, closing out at the end. Stderr goes to
// the test log so a failure shows the process's own words.
func readLines(t *testing.T, cmd *exec.Cmd, out chan<- string) {
	defer close(out)
	cmd.Stderr = os.Stderr
	pipe, err := cmd.StdoutPipe()
	if err != nil {
		t.Error(err)
		return
	}
	if err := cmd.Start(); err != nil {
		t.Error(err)
		return
	}
	sc := bufio.NewScanner(pipe)
	sc.Buffer(make([]byte, 64*1024), 1<<20)
	for sc.Scan() {
		out <- sc.Text()
	}
}
