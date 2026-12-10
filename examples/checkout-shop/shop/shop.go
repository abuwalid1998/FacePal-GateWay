// Package shop is a sandbox test website for FacePal's checkout.js (stage Q, Q.4). It shows the
// integration a merchant builds:
//   - The page loads checkout.js pinned by its SRI hash.
//   - The shop's server creates the request with its merchant-v1 credentials. The amount comes
//     from the server's own order, never from the browser.
//   - The shop's server long-polls the result for the page.
//   - The order is marked paid only by FacePal's signed webhook.
package shop

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"html/template"
	"log/slog"
	"net/http"
	"regexp"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/examples/webhook-receiver/webhook"
)

// Config is what the shop needs. WebhookSecret can be set later with SetWebhookSecret (sandbox keys).
type Config struct {
	Merchant    *Merchant
	TerminalID  string // the shop's registered web terminal
	CheckoutJS  []byte // the built dist/checkout.js, served as the CDN would
	Integrity   string // its sha384 SRI hash from dist/checkout.js.sri
	Version     string // checkout.js version, for its path
	Environment string // "sandbox" or "production": the link host checkout.js accepts
	Price       string // what every test basket costs, e.g. "120.00"
	Currency    string
	Log         *slog.Logger
}

// Order is the shop's own record. Paid only on a verified webhook.
type Order struct {
	ID        string `json:"id"`
	Amount    string `json:"amount"`
	Currency  string `json:"currency"`
	Status    string `json:"status"` // NEW, PAID
	PaymentID string `json:"payment_id,omitempty"`
}

type Shop struct {
	cfg      Config
	mu       sync.Mutex
	orders   map[string]*Order
	requests map[string]string // request ID -> order ID: the page may only follow its own
	hooks    http.Handler
}

var (
	orderID   = regexp.MustCompile(`^ord_[0-9a-f]{16}$`)
	requestID = regexp.MustCompile(`^rq_[0-9A-HJKMNP-TV-Z]{26}$`)
	keyRe     = regexp.MustCompile(`^[A-Za-z0-9_-]{8,100}$`)
)

func New(cfg Config) *Shop {
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	return &Shop{cfg: cfg, orders: map[string]*Order{}, requests: map[string]string{}}
}

// SetWebhookSecret installs the secret issued with the shop's sandbox keys.
func (s *Shop) SetWebhookSecret(secret string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.hooks = &webhook.Receiver{Secret: secret, Handle: s.event}
}

// Handler serves the shop.
func (s *Shop) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", s.page)
	mux.HandleFunc("GET /shop.js", s.script)
	mux.HandleFunc("GET /checkout/{version}/checkout.js", s.checkoutJS)
	mux.HandleFunc("POST /orders", s.newOrder)
	mux.HandleFunc("GET /orders/{id}", s.order)
	mux.HandleFunc("POST /api/facepal/requests", s.create)
	mux.HandleFunc("GET /api/facepal/result", s.result)
	mux.HandleFunc("POST /api/facepal/cancellations", s.cancel)
	mux.HandleFunc("POST /hooks", func(w http.ResponseWriter, r *http.Request) {
		s.mu.Lock()
		h := s.hooks
		s.mu.Unlock()
		if h == nil {
			http.Error(w, "no webhook secret yet", http.StatusServiceUnavailable)
			return
		}
		h.ServeHTTP(w, r)
	})
	return mux
}

var pageTmpl = template.Must(template.New("page").Parse(`<!doctype html>
<html lang="{{.Lang}}"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>FacePal sandbox shop</title>
<script src="/checkout/{{.Version}}/checkout.js" integrity="{{.Integrity}}" crossorigin="anonymous"></script>
</head><body>
<h1>FacePal sandbox shop</h1>
<p>Order <span id="order">{{.Order.ID}}</span>: <strong>{{.Order.Currency}} {{.Order.Amount}}</strong></p>
<div id="pay" data-order="{{.Order.ID}}" data-amount="{{.Order.Amount}}" data-currency="{{.Order.Currency}}" data-environment="{{.Environment}}"></div>
<p id="state" aria-live="polite"></p>
<script src="/shop.js"></script>
</body></html>`))

// The page's own script. It shows "Paid" only once the shop's server says the webhook arrived.
const shopJS = `(function () {
  var el = document.getElementById("pay");
  var state = document.getElementById("state");
  var order = el.dataset.order;
  window.FacePal.button(el, {
    createUrl: "/api/facepal/requests", resultUrl: "/api/facepal/result", cancelUrl: "/api/facepal/cancellations",
    orderId: order, amount: el.dataset.amount, currency: el.dataset.currency, environment: el.dataset.environment,
    onComplete: function () {
      state.textContent = "Approved. Confirming with the bank…";
      (function check(n) {
        fetch("/orders/" + order, { cache: "no-store" }).then(function (r) { return r.json(); }).then(function (o) {
          if (o.status === "PAID") { state.textContent = "Order paid"; state.dataset.paid = "true"; }
          else if (n > 0) setTimeout(function () { check(n - 1); }, 1000);
        });
      })(60);
    }
  });
})();`

func (s *Shop) page(w http.ResponseWriter, r *http.Request) {
	o := s.newOrderRecord()
	lang := "en"
	if r.URL.Query().Get("lang") == "ar" {
		lang = "ar"
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'")
	w.Header().Set("Cache-Control", "no-store")
	_ = pageTmpl.Execute(w, map[string]any{
		"Lang": lang, "Version": s.cfg.Version, "Integrity": s.cfg.Integrity, "Order": o, "Environment": s.cfg.Environment,
	})
}

func (s *Shop) script(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
	_, _ = w.Write([]byte(shopJS))
}

// checkoutJS stands in for the CDN: one immutable file per version.
func (s *Shop) checkoutJS(w http.ResponseWriter, r *http.Request) {
	if r.PathValue("version") != s.cfg.Version {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
	w.Header().Set("Access-Control-Allow-Origin", "*")
	w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
	_, _ = w.Write(s.cfg.CheckoutJS)
}

func (s *Shop) newOrderRecord() *Order {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	o := &Order{ID: "ord_" + hex.EncodeToString(b), Amount: s.cfg.Price, Currency: s.cfg.Currency, Status: "NEW"}
	s.mu.Lock()
	s.orders[o.ID] = o
	s.mu.Unlock()
	return o
}

func (s *Shop) newOrder(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusCreated, s.newOrderRecord())
}

func (s *Shop) order(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	o, ok := s.orders[r.PathValue("id")]
	var c Order
	if ok {
		c = *o
	}
	s.mu.Unlock()
	if !ok {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, c)
}

// create asks FacePal for a request for the order's own amount. The browser's Idempotency-Key
// is namespaced by order, so one shopper's key can never collide with another's.
func (s *Shop) create(w http.ResponseWriter, r *http.Request) {
	key := r.Header.Get("Idempotency-Key")
	if !keyRe.MatchString(key) {
		http.Error(w, "Idempotency-Key needed", http.StatusBadRequest)
		return
	}
	var in struct {
		OrderID  string `json:"order_id"`
		Amount   string `json:"amount"`
		Currency string `json:"currency"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&in); err != nil || !orderID.MatchString(in.OrderID) {
		http.Error(w, "order_id needed", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	o, ok := s.orders[in.OrderID]
	var c Order
	if ok {
		c = *o
	}
	s.mu.Unlock()
	switch {
	case !ok:
		http.Error(w, "no such order", http.StatusNotFound)
		return
	case c.Status != "NEW":
		http.Error(w, "order already paid", http.StatusConflict)
		return
	case in.Amount != c.Amount || in.Currency != c.Currency:
		// The page showed something else: never charge what the browser says.
		http.Error(w, "amount differs from the order", http.StatusConflict)
		return
	}
	status, raw, err := s.cfg.Merchant.Do(r.Context(), "POST", "/v1/payment-requests", map[string]any{
		"terminal_id": s.cfg.TerminalID, "amount": c.Amount, "currency": c.Currency,
		"order_reference": c.ID, "channel": "online",
	}, "shop-"+c.ID+"-"+key)
	if err != nil {
		s.cfg.Log.Warn("merchant API unreachable", "order_id", c.ID, "err", err)
		http.Error(w, "FacePal unreachable", http.StatusBadGateway)
		return
	}
	if status == http.StatusCreated || status == http.StatusOK {
		var made struct {
			ID string `json:"id"`
		}
		if json.Unmarshal(raw, &made) == nil && requestID.MatchString(made.ID) {
			s.mu.Lock()
			s.requests[made.ID] = c.ID
			s.mu.Unlock()
		}
	}
	passOn(w, status, raw)
}

func (s *Shop) ownRequest(id string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, ok := s.requests[id]
	return ok
}

func (s *Shop) result(w http.ResponseWriter, r *http.Request) {
	id := r.URL.Query().Get("request_id")
	if !requestID.MatchString(id) || !s.ownRequest(id) {
		http.NotFound(w, r)
		return
	}
	status, raw, err := s.cfg.Merchant.Do(r.Context(), "GET", "/v1/payment-requests/"+id+"/result?wait=25", nil, "")
	if err != nil {
		http.Error(w, "FacePal unreachable", http.StatusBadGateway)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	passOn(w, status, raw)
}

func (s *Shop) cancel(w http.ResponseWriter, r *http.Request) {
	key := r.Header.Get("Idempotency-Key")
	var in struct {
		RequestID string `json:"request_id"`
	}
	if !keyRe.MatchString(key) || json.NewDecoder(http.MaxBytesReader(w, r.Body, 1024)).Decode(&in) != nil ||
		!requestID.MatchString(in.RequestID) || !s.ownRequest(in.RequestID) {
		http.Error(w, "request_id and Idempotency-Key needed", http.StatusBadRequest)
		return
	}
	status, raw, err := s.cfg.Merchant.Do(r.Context(), "POST", "/v1/payment-requests/"+in.RequestID+"/cancellations", nil, "shop-cancel-"+key)
	if err != nil {
		http.Error(w, "FacePal unreachable", http.StatusBadGateway)
		return
	}
	passOn(w, status, raw)
}

// event marks the order paid on FacePal's signed word that the merchant was credited.
func (s *Shop) event(e webhook.Event) error {
	if e.Type != "merchant.credited" && e.Type != "payment.final" {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	o, ok := s.orders[e.OrderReference]
	if !ok {
		return nil // not this shop's order
	}
	if e.Amount != o.Amount || e.Currency != o.Currency {
		s.cfg.Log.Error("webhook amount differs from the order", "order_id", o.ID, "event_id", e.ID)
		return nil
	}
	if o.Status != "PAID" {
		o.Status = "PAID"
		o.PaymentID = e.PaymentID
		s.cfg.Log.Info("order paid", "order_id", o.ID, "event_id", e.ID, "at", time.Now().UTC().Format(time.RFC3339))
	}
	return nil
}

func passOn(w http.ResponseWriter, status int, raw []byte) {
	ct := "application/json"
	if status >= 400 {
		ct = "application/problem+json"
	}
	w.Header().Set("Content-Type", ct)
	w.WriteHeader(status)
	_, _ = w.Write(raw)
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}
