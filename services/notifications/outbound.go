package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"syscall"
	"time"

	"github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

// errBlockedAddress: the URL resolves to an address FacePal must not call (ADR-0017, 0018).
var errBlockedAddress = errors.New("address not allowed")

// publicAddress is false for loopback, private, link-local, CGNAT, multicast and unspecified
// addresses: a webhook URL must not reach the cluster, the node or cloud metadata.
func publicAddress(a netip.Addr) bool {
	a = a.Unmap()
	if !a.IsValid() || a.IsLoopback() || a.IsPrivate() || a.IsLinkLocalUnicast() || a.IsLinkLocalMulticast() ||
		a.IsMulticast() || a.IsUnspecified() || a.IsInterfaceLocalMulticast() {
		return false
	}
	for _, p := range blockedPrefixes {
		if p.Contains(a) {
			return false
		}
	}
	return true
}

var blockedPrefixes = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),
	netip.MustParsePrefix("100.64.0.0/10"), // CGNAT, also some cloud internals
	netip.MustParsePrefix("192.0.0.0/24"),
	netip.MustParsePrefix("198.18.0.0/15"),
	netip.MustParsePrefix("240.0.0.0/4"),
	netip.MustParsePrefix("64:ff9b::/96"), // NAT64 can map to private IPv4
}

// checkURL refuses a webhook URL that is not HTTPS (HTTP too when allowLocal), carries
// credentials, or resolves to an address publicAddress refuses. The dialer checks again at
// connection time, so a DNS answer that changes later cannot get through.
func checkURL(ctx context.Context, raw string, allowLocal bool) error {
	u, err := url.Parse(raw)
	if err != nil || len(raw) > 2048 || u.Host == "" || u.User != nil || u.Fragment != "" {
		return errors.New("not an absolute URL without credentials")
	}
	if u.Scheme != "https" && (!allowLocal || u.Scheme != "http") {
		return errors.New("webhooks need https")
	}
	if allowLocal {
		return nil
	}
	host := u.Hostname()
	if a, err := netip.ParseAddr(host); err == nil {
		if !publicAddress(a) {
			return errBlockedAddress
		}
		return nil
	}
	addrs, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if err != nil || len(addrs) == 0 {
		return errors.New("host does not resolve")
	}
	for _, a := range addrs {
		if !publicAddress(a) {
			return errBlockedAddress
		}
	}
	return nil
}

// safeDialer refuses to connect to a non-public address, whatever DNS said earlier.
func safeDialer(allowLocal bool) *net.Dialer {
	d := &net.Dialer{Timeout: 5 * time.Second}
	if !allowLocal {
		d.Control = func(_, address string, _ syscall.RawConn) error {
			ap, err := netip.ParseAddrPort(address)
			if err != nil || !publicAddress(ap.Addr()) {
				return errBlockedAddress
			}
			return nil
		}
	}
	return d
}

// WebhookSender posts one signed delivery and returns the HTTP status.
type WebhookSender interface {
	Send(ctx context.Context, url string, body []byte, signature string) (int, error)
}

// HTTPWebhooks sends over the safe dialer: no proxy, no redirects, 10 s per attempt.
type HTTPWebhooks struct{ client *http.Client }

func NewHTTPWebhooks(timeout time.Duration, allowLocal bool) *HTTPWebhooks {
	tr := &http.Transport{
		DialContext:           safeDialer(allowLocal).DialContext,
		TLSClientConfig:       &tls.Config{MinVersion: tls.VersionTLS12},
		TLSHandshakeTimeout:   5 * time.Second,
		ResponseHeaderTimeout: timeout,
		MaxIdleConnsPerHost:   4,
		ForceAttemptHTTP2:     true,
	}
	return &HTTPWebhooks{client: &http.Client{
		Transport:     tr,
		Timeout:       timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
}

func (h *HTTPWebhooks) Send(ctx context.Context, target string, body []byte, signature string) (int, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", "FacePal-Webhooks/1")
	req.Header.Set(crypto.SignatureHeader, signature)
	resp, err := h.client.Do(req)
	if err != nil {
		if strings.Contains(err.Error(), errBlockedAddress.Error()) {
			return 0, errBlockedAddress
		}
		return 0, err
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
	_ = resp.Body.Close()
	return resp.StatusCode, nil
}

// PushMessage is everything a push may carry (N.1): which request to open and a line to show.
// Never an amount, an account or a customer detail; the app fetches the request itself.
type PushMessage struct {
	RequestID string `json:"request_id"`
	Display   string `json:"display"`
}

// PushOutcome classifies a provider's answer.
type PushOutcome int

const (
	PushDelivered    PushOutcome = iota
	PushRetry                    // 429, 5xx, network: try again before the deadline
	PushUnregistered             // the token is dead: forget it
	PushRejected                 // the provider refused the message: do not retry
)

// PushSender delivers to one platform (FCM or APNs).
type PushSender interface {
	Push(ctx context.Context, token string, m PushMessage, expires time.Time) (PushOutcome, int, error)
}

func statusError(status int, reason string) error {
	if reason == "" {
		return fmt.Errorf("status %d", status)
	}
	return fmt.Errorf("status %d %s", status, reason)
}
