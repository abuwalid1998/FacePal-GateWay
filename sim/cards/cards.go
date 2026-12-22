// Package cards simulates the card side of stage T (ADR-0025) for the sandbox: the issuer's push
// provisioning, the Visa Token Service and Mastercard MDES token requestor APIs (the parts
// FacePal's token service uses), the card network with its issuers, and an acquirer running
// contracts/pci/card-acquiring-v1.yaml.
//
// It checks requests as the schemes do: VTS with x-pay-token and the API key, MDES with OAuth
// 1.0a RSA-SHA256 (libs/go/schemeauth). Card numbers live only here, in the "issuer" and the
// "network"; nothing logs them. A token's digits leave only in a payment data or transact
// answer, and a cryptogram is good for one authorisation within ten minutes.
//
// Where the real schemes encrypt an answer for the token requestor (VTS encTokenInfo, MDES
// encryptedPayload), the simulator answers in clear inside the sandbox; the token service's
// clients name those fields in one place each.
package cards

import (
	"bytes"
	"crypto/hmac"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"math/big"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
	"github.com/abuwalid1998/facepal-gateway/libs/go/schemeauth"
	"github.com/abuwalid1998/facepal-gateway/sim/internal/simkit"
)

// Scenarios this simulator knows (simkit). Arm them by card last four digits, token reference
// or payment ID (settlement-not-ready: by date).
var Scenarios = []string{"scheme-unavailable", "not-eligible", "acquirer-unavailable", "acquirer-slow:", "issuer-decline",
	"settle-missing", "settle-amount:", "settlement-not-ready"}

// Config is what the token requestor (FacePal) and the simulator agreed at onboarding.
type Config struct {
	VTSAPIKey       string
	VTSSecret       []byte
	MDESConsumerKey string
	MDESKey         *rsa.PublicKey
	// Where token status changes are sent (the token service's /v1/schemes/... routes).
	NotifyVTS, NotifyMDES string
}

// Card is a sandbox card held by its "issuer". Seeded: see TestCards.
type Card struct {
	Number       string
	Scheme       string
	ExpiryMonth  string
	ExpiryYear   string
	Balance      money.Money
	AlwaysCode   string // a fixed ISO 8583 answer, e.g. "05"
	NotEligible  bool   // the issuer refuses to tokenise it
	Last4        string
	provisioning []string
}

// TestCards are the sandbox cards (well-known scheme test numbers, Luhn-valid).
func TestCards() []*Card {
	ils := func(a string) money.Money { m, _ := money.Parse(a, "ILS"); return m }
	return []*Card{
		{Number: "4111111111111111", Scheme: "visa", ExpiryMonth: "12", ExpiryYear: "2030", Balance: ils("5000.00")},
		{Number: "4000000000000002", Scheme: "visa", ExpiryMonth: "12", ExpiryYear: "2030", Balance: ils("5000.00"), AlwaysCode: "05"},
		{Number: "4000000000000069", Scheme: "visa", ExpiryMonth: "12", ExpiryYear: "2030", Balance: ils("5000.00"), NotEligible: true},
		{Number: "5555555555554444", Scheme: "mastercard", ExpiryMonth: "12", ExpiryYear: "2030", Balance: ils("5000.00")},
		{Number: "5105105105105100", Scheme: "mastercard", ExpiryMonth: "12", ExpiryYear: "2030", Balance: ils("10.00")},
	}
}

type token struct {
	Ref         string // VTS vProvisionedTokenID or MDES tokenUniqueReference
	Scheme      string
	Number      string
	ExpiryMonth string
	ExpiryYear  string
	Status      string // ACTIVE, SUSPENDED, DEACTIVATED
	card        *Card
}

type cryptogram struct {
	token  string
	issued time.Time
	used   bool
}

// Authorisation is the acquirer's record (card-acquiring-v1).
type Authorisation struct {
	AuthorisationID   string `json:"authorisation_id"`
	Status            string `json:"status"`
	ResponseCode      string `json:"response_code,omitempty"`
	AuthorisationCode string `json:"authorisation_code,omitempty"`
	NetworkReference  string `json:"network_reference,omitempty"`
	fingerprint       string
	amount            money.Money
	card              *Card
	approvedAt        time.Time
	settle            string // the settle-* scenario this one was armed with
}

// Sim is the whole card world.
type Sim struct {
	cfg    Config
	Now    func() time.Time
	book   *simkit.Book
	client *http.Client

	mu          sync.Mutex
	cards       map[string]*Card // by number
	receipts    map[string]*Card // push-provisioning payloads
	tokens      map[string]*token
	byNumber    map[string]*token
	cryptograms map[string]*cryptogram // by cryptogram value
	auths       map[string]*Authorisation
	nonces      map[string]time.Time
	netKey      []byte
}

func New(cfg Config) *Sim {
	s := &Sim{cfg: cfg, Now: time.Now, book: simkit.NewBook(Scenarios...), client: &http.Client{Timeout: 5 * time.Second},
		cards: map[string]*Card{}, receipts: map[string]*Card{}, tokens: map[string]*token{}, byNumber: map[string]*token{},
		cryptograms: map[string]*cryptogram{}, auths: map[string]*Authorisation{}, nonces: map[string]time.Time{},
		netKey: randBytes(32)}
	for _, c := range TestCards() {
		c.Last4 = c.Number[len(c.Number)-4:]
		s.cards[c.Number] = c
	}
	return s
}

// Routes serves every role on one port (plain HTTP inside the sandbox).
func (s *Sim) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /issuer/v1/push-provisioning", s.pushProvisioning)

	mux.HandleFunc("POST /vts/provisionedTokens", s.vts(s.vtsProvision))
	mux.HandleFunc("POST /vts/provisionedTokens/{id}/payment", s.vts(s.vtsPayment))
	mux.HandleFunc("POST /vts/provisionedTokens/{id}/{action}", s.vts(s.vtsLifecycle))

	mux.HandleFunc("POST /mdes/digitization/static/1/0/tokenize", s.mdes(s.mdesTokenize))
	mux.HandleFunc("POST /mdes/digitization/static/1/0/{action}", s.mdes(s.mdesLifecycle))
	mux.HandleFunc("POST /mdes/remotetransaction/static/1/0/transact", s.mdes(s.mdesTransact))

	mux.Handle("POST /acquirer/v1/authorisations", httpkit.RequireIdempotencyKey(http.HandlerFunc(s.authorise)))
	mux.HandleFunc("GET /acquirer/v1/authorisations/{id}", s.getAuthorisation)
	mux.Handle("POST /acquirer/v1/authorisations/{id}/reversals", httpkit.RequireIdempotencyKey(http.HandlerFunc(s.reverse)))

	mux.HandleFunc("GET /acquirer/v1/settlements/{date}", s.settlement)

	mux.Handle("/admin/scenarios", s.book.AdminHandler())
	mux.HandleFunc("POST /admin/tokens/{ref}/status", s.adminTokenStatus)
	mux.HandleFunc("GET /admin/cards/{last4}/tokens", s.adminCardTokens)
	return httpkit.Trace(mux)
}

// --- issuer ---

// pushProvisioning is the issuer's side: it asks the scheme for an opaque payload FacePal can
// pass on but not read. Only the issuer (the bank, or a test playing it) ever sends a card
// number, and only here.
func (s *Sim) pushProvisioning(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Scheme      string `json:"scheme"`
		Number      string `json:"card_number"`
		ExpiryMonth string `json:"expiry_month"`
		ExpiryYear  string `json:"expiry_year"`
	}
	if err := httpkit.Decode(r, &in); err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "body does not parse")
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	c := s.cards[in.Number]
	if c == nil || c.Scheme != in.Scheme || c.ExpiryMonth != in.ExpiryMonth || c.ExpiryYear != in.ExpiryYear {
		httpkit.Problem(w, 404, "CARD_UNKNOWN", "no such sandbox card")
		return
	}
	var payload string
	if c.Scheme == "mastercard" {
		payload = "PAR" + strings.ToUpper(hex.EncodeToString(randBytes(16))) // MDES pushAccountReceipt
	} else {
		payload = jweLike() // VTS encrypted payment instrument
	}
	s.receipts[payload] = c
	httpkit.JSON(w, 200, map[string]string{"provisioning_payload": payload})
}

// --- VTS ---

func (s *Sim) vts(next func(http.ResponseWriter, *http.Request, []byte)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
		if err != nil {
			httpkit.Problem(w, 400, "INVALID_REQUEST", "body")
			return
		}
		if r.URL.Query().Get("apiKey") != s.cfg.VTSAPIKey ||
			schemeauth.VerifyXPayToken(s.cfg.VTSSecret, r.Header.Get("x-pay-token"), s.Now(), 5*time.Minute, r.URL.Path, r.URL.RawQuery, body) != nil {
			vtsError(w, 401, "unauthorized")
			return
		}
		next(w, r, body)
	}
}

func vtsError(w http.ResponseWriter, status int, reason string) {
	httpkit.JSON(w, status, map[string]any{"errorResponse": map[string]any{"status": status, "reason": reason}})
}

func (s *Sim) vtsProvision(w http.ResponseWriter, r *http.Request, body []byte) {
	var in struct {
		ClientAppID           string   `json:"clientAppID"`
		ClientWalletAccountID string   `json:"clientWalletAccountID"`
		EncPaymentInstrument  string   `json:"encPaymentInstrument"`
		ProtectionType        string   `json:"protectionType"`
		PresentationType      []string `json:"presentationType"`
	}
	if strictJSON(body, &in) != nil || in.EncPaymentInstrument == "" {
		vtsError(w, 400, "invalidParameter")
		return
	}
	s.mu.Lock()
	c := s.receipts[in.EncPaymentInstrument]
	s.mu.Unlock()
	if c == nil || c.Scheme != "visa" {
		vtsError(w, 400, "invalidParameter")
		return
	}
	switch sc, _ := s.book.Pick(r, c.Last4); {
	case sc == "scheme-unavailable":
		vtsError(w, 503, "serviceUnavailable")
		return
	case sc == "not-eligible" || c.NotEligible:
		vtsError(w, 403, "cardNotEligible")
		return
	}
	t := s.issue(c, "visa", "vpt_"+hex.EncodeToString(randBytes(12)))
	httpkit.JSON(w, 200, map[string]any{
		"vProvisionedTokenID": t.Ref,
		"paymentInstrument":   map[string]any{"last4": c.Last4, "expirationDate": map[string]string{"month": c.ExpiryMonth, "year": c.ExpiryYear}},
		"tokenInfo": map[string]any{"tokenStatus": t.Status, "last4": t.Number[len(t.Number)-4:],
			"expirationDate": map[string]string{"month": t.ExpiryMonth, "year": t.ExpiryYear}},
	})
}

func (s *Sim) vtsPayment(w http.ResponseWriter, r *http.Request, body []byte) {
	var in struct {
		ClientPaymentDataID string `json:"clientPaymentDataID"`
	}
	if strictJSON(body, &in) != nil {
		vtsError(w, 400, "invalidParameter")
		return
	}
	if sc, _ := s.book.Pick(r, r.PathValue("id")); sc == "scheme-unavailable" {
		vtsError(w, 503, "serviceUnavailable")
		return
	}
	t, crypt, ok := s.cryptogramFor(r.PathValue("id"))
	if !ok {
		vtsError(w, 404, "tokenNotFound")
		return
	}
	if t.Status != "ACTIVE" {
		vtsError(w, 403, "tokenNotActive")
		return
	}
	httpkit.JSON(w, 200, map[string]any{
		"tokenInfo":      map[string]any{"token": t.Number, "expirationDate": map[string]string{"month": t.ExpiryMonth, "year": t.ExpiryYear}},
		"cryptogramInfo": map[string]any{"cryptogram": crypt, "eci": "07"},
	})
}

func (s *Sim) vtsLifecycle(w http.ResponseWriter, r *http.Request, body []byte) {
	next := map[string]string{"suspend": "SUSPENDED", "resume": "ACTIVE", "delete": "DEACTIVATED"}[r.PathValue("action")]
	if next == "" {
		vtsError(w, 404, "notFound")
		return
	}
	var in struct {
		UpdateReason struct {
			ReasonCode string `json:"reasonCode"`
			ReasonDesc string `json:"reasonDesc"`
		} `json:"updateReason"`
	}
	if len(body) > 0 && strictJSON(body, &in) != nil {
		vtsError(w, 400, "invalidParameter")
		return
	}
	status, ok := s.setStatus(r.PathValue("id"), "visa", next)
	if !ok {
		vtsError(w, 404, "tokenNotFound")
		return
	}
	httpkit.JSON(w, 200, map[string]string{"tokenStatus": status})
}

// --- MDES ---

func (s *Sim) mdes(next func(http.ResponseWriter, *http.Request, []byte)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
		if err != nil {
			httpkit.Problem(w, 400, "INVALID_REQUEST", "body")
			return
		}
		u := "http://" + r.Host + r.URL.RequestURI()
		nonce, err := schemeauth.VerifyOAuth1(r.Header.Get("Authorization"), s.cfg.MDESConsumerKey, s.cfg.MDESKey, s.Now(), 5*time.Minute, r.Method, u, body)
		if err == nil {
			s.mu.Lock()
			if _, seen := s.nonces[nonce]; seen {
				err = schemeauth.ErrUnauthorised
			}
			s.nonces[nonce] = s.Now()
			s.mu.Unlock()
		}
		if err != nil {
			mdesError(w, 401, "AUTHORIZATION_FAILED")
			return
		}
		next(w, r, body)
	}
}

func mdesError(w http.ResponseWriter, status int, code string) {
	httpkit.JSON(w, status, map[string]any{"errorCode": code, "errorDescription": code,
		"errors": []map[string]string{{"Source": "MDES", "ReasonCode": code}}})
}

func (s *Sim) mdesTokenize(w http.ResponseWriter, r *http.Request, body []byte) {
	var in struct {
		RequestID          string `json:"requestId"`
		ResponseHost       string `json:"responseHost"`
		TokenType          string `json:"tokenType"`
		TokenRequestorID   string `json:"tokenRequestorId"`
		TaskID             string `json:"taskId"`
		FundingAccountInfo struct {
			PushAccountReceipt string `json:"pushAccountReceipt"`
		} `json:"fundingAccountInfo"`
		ConsumerLanguage string `json:"consumerLanguage"`
	}
	if strictJSON(body, &in) != nil || in.RequestID == "" || in.FundingAccountInfo.PushAccountReceipt == "" {
		mdesError(w, 400, "INVALID_FIELD_VALUE")
		return
	}
	s.mu.Lock()
	c := s.receipts[in.FundingAccountInfo.PushAccountReceipt]
	s.mu.Unlock()
	if c == nil || c.Scheme != "mastercard" {
		mdesError(w, 400, "INVALID_PUSH_ACCOUNT_RECEIPT")
		return
	}
	sc, _ := s.book.Pick(r, c.Last4)
	if sc == "scheme-unavailable" {
		mdesError(w, 503, "SERVICE_UNAVAILABLE")
		return
	}
	resp := map[string]any{"responseId": in.RequestID, "responseHost": "sandbox.mdes.sim"}
	if sc == "not-eligible" || c.NotEligible {
		resp["decision"] = "DECLINED"
		httpkit.JSON(w, 200, resp)
		return
	}
	t := s.issue(c, "mastercard", "DM4MMC"+strings.ToUpper(hex.EncodeToString(randBytes(14))))
	resp["decision"] = "APPROVED"
	resp["tokenUniqueReference"] = t.Ref
	resp["panUniqueReference"] = "FM4MMC" + strings.ToUpper(hex.EncodeToString(randBytes(8)))
	resp["tokenInfo"] = map[string]any{"tokenPanSuffix": t.Number[len(t.Number)-4:], "accountPanSuffix": c.Last4,
		"tokenExpiry": t.ExpiryMonth + t.ExpiryYear[2:], "dsrpCapable": true}
	httpkit.JSON(w, 200, resp)
}

func (s *Sim) mdesLifecycle(w http.ResponseWriter, r *http.Request, body []byte) {
	next := map[string]string{"suspend": "SUSPENDED", "unsuspend": "ACTIVE", "delete": "DEACTIVATED"}[r.PathValue("action")]
	if next == "" {
		mdesError(w, 404, "NOT_FOUND")
		return
	}
	var in struct {
		RequestID             string   `json:"requestId"`
		ResponseHost          string   `json:"responseHost"`
		TokenUniqueReferences []string `json:"tokenUniqueReferences"`
		CausedBy              string   `json:"causedBy"`
		ReasonCode            string   `json:"reasonCode"`
	}
	if strictJSON(body, &in) != nil || in.RequestID == "" || len(in.TokenUniqueReferences) == 0 {
		mdesError(w, 400, "INVALID_FIELD_VALUE")
		return
	}
	var out []map[string]string
	for _, ref := range in.TokenUniqueReferences {
		status, ok := s.setStatus(ref, "mastercard", next)
		if !ok {
			mdesError(w, 400, "INVALID_TOKEN_UNIQUE_REFERENCE")
			return
		}
		out = append(out, map[string]string{"tokenUniqueReference": ref, "status": status})
	}
	httpkit.JSON(w, 200, map[string]any{"responseId": in.RequestID, "tokens": out})
}

func (s *Sim) mdesTransact(w http.ResponseWriter, r *http.Request, body []byte) {
	var in struct {
		RequestID            string `json:"requestId"`
		TokenUniqueReference string `json:"tokenUniqueReference"`
		DsrpType             string `json:"dsrpType"`
		UnpredictableNumber  string `json:"unpredictableNumber"`
	}
	if strictJSON(body, &in) != nil || in.RequestID == "" || in.DsrpType != "UCAF" {
		mdesError(w, 400, "INVALID_FIELD_VALUE")
		return
	}
	if sc, _ := s.book.Pick(r, in.TokenUniqueReference); sc == "scheme-unavailable" {
		mdesError(w, 503, "SERVICE_UNAVAILABLE")
		return
	}
	t, crypt, ok := s.cryptogramFor(in.TokenUniqueReference)
	if !ok {
		mdesError(w, 400, "INVALID_TOKEN_UNIQUE_REFERENCE")
		return
	}
	if t.Status != "ACTIVE" {
		mdesError(w, 400, "INVALID_TOKEN_STATUS")
		return
	}
	httpkit.JSON(w, 200, map[string]any{"responseId": in.RequestID, "transactionData": map[string]any{
		"accountNumber": t.Number, "applicationExpiryDate": t.ExpiryYear[2:] + t.ExpiryMonth + "31",
		"de48se43Data": crypt, "eci": "02"}})
}

// --- tokens and the network ---

func (s *Sim) issue(c *Card, scheme, ref string) *token {
	s.mu.Lock()
	defer s.mu.Unlock()
	bin := map[string]string{"visa": "489537", "mastercard": "522222"}[scheme]
	var number string
	for number == "" || s.byNumber[number] != nil || s.cards[number] != nil {
		number = luhnComplete(bin + randDigits(9))
	}
	t := &token{Ref: ref, Scheme: scheme, Number: number, ExpiryMonth: "11", ExpiryYear: "2029", Status: "ACTIVE", card: c}
	s.tokens[ref] = t
	s.byNumber[number] = t
	return t
}

func (s *Sim) cryptogramFor(ref string) (*token, string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t := s.tokens[ref]
	if t == nil {
		return nil, "", false
	}
	m := hmac.New(sha256.New, s.netKey)
	m.Write([]byte(t.Number))
	m.Write(randBytes(8))
	crypt := base64.StdEncoding.EncodeToString(m.Sum(nil)[:20])
	s.cryptograms[crypt] = &cryptogram{token: t.Ref, issued: s.Now()}
	return t, crypt, true
}

func (s *Sim) setStatus(ref, scheme, next string) (string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t := s.tokens[ref]
	if t == nil || t.Scheme != scheme {
		return "", false
	}
	if t.Status != "DEACTIVATED" { // a deleted token stays deleted
		t.Status = next
	}
	return t.Status, true
}

// --- acquirer (card-acquiring-v1) and the network's decision ---

type authRequest struct {
	AuthorisationID string `json:"authorisation_id"`
	Merchant        struct {
		ID         string `json:"id"`
		Name       string `json:"name"`
		TerminalID string `json:"terminal_id,omitempty"`
	} `json:"merchant"`
	Amount       string `json:"amount"`
	Currency     string `json:"currency"`
	PaymentToken struct {
		Scheme      string `json:"scheme"`
		Value       string `json:"value"`
		ExpiryMonth string `json:"expiry_month"`
		ExpiryYear  string `json:"expiry_year"`
		Cryptogram  string `json:"cryptogram"`
		ECI         string `json:"eci"`
	} `json:"payment_token"`
}

func (s *Sim) authorise(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	var in authRequest
	if strictJSON(body, &in) != nil || in.AuthorisationID == "" {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "body does not follow card-acquiring-v1")
		return
	}
	amount, err := money.Parse(in.Amount, in.Currency)
	if err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", err.Error())
		return
	}
	sum := sha256.Sum256(body)
	fp := hex.EncodeToString(sum[:])
	sc, err := s.book.Pick(r, in.AuthorisationID)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	if sc == "acquirer-unavailable" {
		httpkit.Problem(w, 503, "ACQUIRER_UNAVAILABLE", "try again")
		return
	}
	s.mu.Lock()
	if a := s.auths[in.AuthorisationID]; a != nil {
		s.mu.Unlock()
		if a.fingerprint != "" && a.fingerprint != fp {
			httpkit.Problem(w, 409, "IDEMPOTENCY_MISMATCH", "another body for this authorisation")
			return
		}
		httpkit.JSON(w, 200, a) // a repeat, or one reversed before it arrived
		return
	}
	a := &Authorisation{AuthorisationID: in.AuthorisationID, fingerprint: fp, amount: amount}
	s.auths[in.AuthorisationID] = a
	a.ResponseCode = s.decide(in, amount, a, sc)
	if a.ResponseCode == "00" {
		a.Status = "APPROVED"
		a.AuthorisationCode = strings.ToUpper(hex.EncodeToString(randBytes(3)))
		a.approvedAt, a.settle = s.Now().UTC(), sc
	} else {
		a.Status = "DECLINED"
	}
	a.NetworkReference = "NR" + strings.ToUpper(hex.EncodeToString(randBytes(8)))
	out := *a
	s.mu.Unlock()
	if d, ok := strings.CutPrefix(sc, "acquirer-slow:"); ok {
		if dur, err := time.ParseDuration(d); err == nil {
			time.Sleep(dur) // done, answered late
		}
	}
	httpkit.JSON(w, 200, out)
}

// decide runs the network (token, expiry, cryptogram) and the issuer (status, funds). Called
// with s.mu held. ISO 8583 field 39 codes.
func (s *Sim) decide(in authRequest, amount money.Money, a *Authorisation, scenario string) string {
	t := s.byNumber[in.PaymentToken.Value]
	switch {
	case t == nil || t.Scheme != in.PaymentToken.Scheme:
		return "14" // invalid card number
	case t.ExpiryMonth != in.PaymentToken.ExpiryMonth || t.ExpiryYear != in.PaymentToken.ExpiryYear:
		return "54" // expired card
	}
	c := s.cryptograms[in.PaymentToken.Cryptogram]
	if c == nil || c.used || c.token != t.Ref || s.Now().Sub(c.issued) > 10*time.Minute {
		return "63" // security violation
	}
	c.used = true
	switch {
	case t.Status == "DEACTIVATED":
		return "14"
	case t.Status != "ACTIVE":
		return "62" // restricted
	case scenario == "issuer-decline":
		return "05"
	case t.card.AlwaysCode != "":
		return t.card.AlwaysCode
	case amount.Currency != t.card.Balance.Currency || amount.Minor > t.card.Balance.Minor:
		return "51" // insufficient funds
	}
	t.card.Balance.Minor -= amount.Minor
	a.card = t.card
	return "00"
}

func (s *Sim) getAuthorisation(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	a := s.auths[r.PathValue("id")]
	var out Authorisation
	if a != nil {
		out = *a
	}
	s.mu.Unlock()
	if a == nil {
		httpkit.Problem(w, 404, "NOT_FOUND", "no such authorisation")
		return
	}
	httpkit.JSON(w, 200, out)
}

func (s *Sim) reverse(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	s.mu.Lock()
	a := s.auths[id]
	if a == nil { // never seen: record it, so a late authorisation is refused
		a = &Authorisation{AuthorisationID: id}
		s.auths[id] = a
	}
	if a.Status == "APPROVED" && a.card != nil {
		a.card.Balance.Minor += a.amount.Minor
	}
	a.Status = "REVERSED"
	out := *a
	s.mu.Unlock()
	httpkit.JSON(w, 200, out)
}

// settlement is the day's file (card-acquiring-v1 getSettlement). The sandbox settles an approved
// authorisation on the day it was made; a real scheme takes one to three days.
func (s *Sim) settlement(w http.ResponseWriter, r *http.Request) {
	day := r.PathValue("date")
	if _, err := time.Parse(time.DateOnly, day); err != nil {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "date is YYYY-MM-DD")
		return
	}
	sc, err := s.book.Pick(r, day)
	if err != nil {
		httpkit.Problem(w, 400, "UNKNOWN_SCENARIO", err.Error())
		return
	}
	if sc == "settlement-not-ready" || day > s.Now().UTC().Format(time.DateOnly) {
		httpkit.Problem(w, 404, "SETTLEMENT_NOT_READY", "no settlement for this day yet")
		return
	}
	var lines []string
	s.mu.Lock()
	for id, a := range s.auths {
		if a.Status != "APPROVED" || a.approvedAt.Format(time.DateOnly) != day || a.settle == "settle-missing" {
			continue
		}
		amount := a.amount.String()
		if v, ok := strings.CutPrefix(a.settle, "settle-amount:"); ok {
			amount = v
		}
		lines = append(lines, strings.Join([]string{id, amount, a.amount.Currency, a.approvedAt.Format(time.RFC3339Nano)}, ","))
	}
	s.mu.Unlock()
	sort.Strings(lines)
	w.Header().Set("Content-Type", "text/csv")
	_, _ = io.WriteString(w, strings.Join(append([]string{"authorisation_id,amount,currency,settled_at"}, lines...), "\n")+"\n")
}

// --- admin ---

// adminTokenStatus plays the issuer or the scheme changing a token (lost card, fraud), and
// notifies the token requestor as the scheme would.
func (s *Sim) adminTokenStatus(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Status string `json:"status"`
	}
	if err := httpkit.Decode(r, &in); err != nil || (in.Status != "ACTIVE" && in.Status != "SUSPENDED" && in.Status != "DEACTIVATED") {
		httpkit.Problem(w, 400, "INVALID_REQUEST", "status is ACTIVE, SUSPENDED or DEACTIVATED")
		return
	}
	ref := r.PathValue("ref")
	s.mu.Lock()
	t := s.tokens[ref]
	s.mu.Unlock()
	if t == nil {
		httpkit.Problem(w, 404, "NOT_FOUND", "no such token")
		return
	}
	status, _ := s.setStatus(ref, t.Scheme, in.Status)
	if err := s.notify(t.Scheme, ref, status); err != nil {
		httpkit.Problem(w, 502, "NOTIFY_FAILED", err.Error())
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Sim) notify(scheme, ref, status string) error {
	var target string
	var body []byte
	if scheme == "visa" {
		target = s.cfg.NotifyVTS
		body, _ = json.Marshal(map[string]string{"vProvisionedTokenID": ref, "eventType": "TOKEN_STATUS_UPDATED", "tokenStatus": status})
	} else {
		target = s.cfg.NotifyMDES
		body, _ = json.Marshal(map[string]any{"requestId": "n" + hex.EncodeToString(randBytes(8)), "responseHost": "sandbox.mdes.sim",
			"tokens": []map[string]string{{"tokenUniqueReference": ref, "status": status}}})
	}
	if target == "" {
		return nil
	}
	req, err := http.NewRequest(http.MethodPost, target, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	if scheme == "visa" {
		req.Header.Set("x-pay-token", schemeauth.XPayToken(s.cfg.VTSSecret, s.Now(), req.URL.Path, req.URL.RawQuery, body))
	}
	resp, err := s.client.Do(req)
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("token requestor answered %d", resp.StatusCode)
	}
	return nil
}

// adminCardTokens lists the tokens of a sandbox card (by its last four digits), so a test can
// see that FacePal deleted a token at the scheme. Never the digits.
func (s *Sim) adminCardTokens(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	out := []map[string]string{}
	for _, t := range s.tokens {
		if t.card.Last4 == r.PathValue("last4") {
			out = append(out, map[string]string{"ref": t.Ref, "scheme": t.Scheme, "status": t.Status})
		}
	}
	s.mu.Unlock()
	httpkit.JSON(w, 200, out)
}

// --- helpers ---

func strictJSON(b []byte, v any) error {
	dec := json.NewDecoder(bytes.NewReader(b))
	dec.DisallowUnknownFields()
	return dec.Decode(v)
}

func randBytes(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return b
}

func randDigits(n int) string {
	var b strings.Builder
	for range n {
		d, _ := rand.Int(rand.Reader, big.NewInt(10))
		b.WriteByte(byte('0' + d.Int64()))
	}
	return b.String()
}

func jweLike() string {
	part := func(n int) string { return base64.RawURLEncoding.EncodeToString(randBytes(n)) }
	return "eyJhbGciOiJBMjU2R0NNS1ciLCJlbmMiOiJBMjU2R0NNIn0." + part(40) + "." + part(12) + "." + part(64) + "." + part(16)
}

// Luhn reports whether a digit string passes the Luhn check.
func Luhn(number string) bool {
	sum, double := 0, false
	for i := len(number) - 1; i >= 0; i-- {
		d := int(number[i] - '0')
		if d < 0 || d > 9 {
			return false
		}
		if double {
			if d *= 2; d > 9 {
				d -= 9
			}
		}
		sum += d
		double = !double
	}
	return len(number) > 0 && sum%10 == 0
}

func luhnComplete(prefix string) string {
	for d := byte('0'); d <= '9'; d++ {
		if n := prefix + string(d); Luhn(n) {
			return n
		}
	}
	panic("unreachable")
}
