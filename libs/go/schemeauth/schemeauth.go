// Package schemeauth signs and checks requests the way the card schemes' token APIs do
// (stage T, ADR-0025): Visa's x-pay-token (HMAC-SHA256 with the API shared secret) and
// Mastercard's OAuth 1.0a with RSA-SHA256 and a body hash. The token service signs; the card
// simulator (sim/cards) checks. Both formats must be confirmed against the schemes' current
// sandbox documentation at onboarding; this package is the one place to change if they differ.
package schemeauth

import (
	"crypto"
	"crypto/hmac"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"time"
)

// XPayToken returns "xv2:<unix seconds>:<hex HMAC-SHA256(secret, ts + resourcePath + query +
// body)>". resourcePath is the URL path without its leading slash and without the product
// segment ("/vts/provisionedTokens" -> "provisionedTokens"); query is the raw query string.
func XPayToken(secret []byte, at time.Time, path, rawQuery string, body []byte) string {
	ts := strconv.FormatInt(at.Unix(), 10)
	return "xv2:" + ts + ":" + xpayMAC(secret, ts, path, rawQuery, body)
}

func xpayMAC(secret []byte, ts, path, rawQuery string, body []byte) string {
	m := hmac.New(sha256.New, secret)
	m.Write([]byte(ts + resourcePath(path) + rawQuery))
	m.Write(body)
	return hex.EncodeToString(m.Sum(nil))
}

func resourcePath(p string) string {
	p = strings.TrimPrefix(p, "/")
	if _, rest, ok := strings.Cut(p, "/"); ok {
		return rest
	}
	return p
}

// ErrUnauthorised is every verification failure; the reason is not told to the caller.
var ErrUnauthorised = errors.New("request signature not valid")

// VerifyXPayToken checks the token and that its time is within skew of now.
func VerifyXPayToken(secret []byte, token string, now time.Time, skew time.Duration, path, rawQuery string, body []byte) error {
	parts := strings.Split(token, ":")
	if len(parts) != 3 || parts[0] != "xv2" {
		return ErrUnauthorised
	}
	ts, err := strconv.ParseInt(parts[1], 10, 64)
	if err != nil {
		return ErrUnauthorised
	}
	if d := now.Sub(time.Unix(ts, 0)); d > skew || d < -skew {
		return ErrUnauthorised
	}
	want := xpayMAC(secret, parts[1], path, rawQuery, body)
	if subtle.ConstantTimeCompare([]byte(want), []byte(parts[2])) != 1 {
		return ErrUnauthorised
	}
	return nil
}

// OAuth1 signs with RSA-SHA256 (RFC 5849 with the oauth_body_hash extension), as Mastercard's
// APIs expect.
type OAuth1 struct {
	ConsumerKey string
	Key         *rsa.PrivateKey
	Now         func() time.Time
}

// Header returns the Authorization header value for the request.
func (o OAuth1) Header(method, rawURL string, body []byte) (string, error) {
	nonce := make([]byte, 12)
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	now := time.Now
	if o.Now != nil {
		now = o.Now
	}
	params := map[string]string{
		"oauth_body_hash":        bodyHash(body),
		"oauth_consumer_key":     o.ConsumerKey,
		"oauth_nonce":            hex.EncodeToString(nonce),
		"oauth_signature_method": "RSA-SHA256",
		"oauth_timestamp":        strconv.FormatInt(now().Unix(), 10),
		"oauth_version":          "1.0",
	}
	base, err := BaseString(method, rawURL, params)
	if err != nil {
		return "", err
	}
	digest := sha256.Sum256([]byte(base))
	sig, err := rsa.SignPKCS1v15(rand.Reader, o.Key, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	params["oauth_signature"] = base64.StdEncoding.EncodeToString(sig)
	keys := make([]string, 0, len(params))
	for k := range params {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	var b strings.Builder
	b.WriteString("OAuth ")
	for i, k := range keys {
		if i > 0 {
			b.WriteString(",")
		}
		fmt.Fprintf(&b, `%s="%s"`, k, encode(params[k]))
	}
	return b.String(), nil
}

// VerifyOAuth1 checks an Authorization header against the consumer's public key: the
// signature, the body hash, the consumer key and a timestamp within skew of now. It returns
// the nonce so the caller can refuse a repeat.
func VerifyOAuth1(header, consumerKey string, pub *rsa.PublicKey, now time.Time, skew time.Duration, method, rawURL string, body []byte) (string, error) {
	params, err := parseHeader(header)
	if err != nil {
		return "", ErrUnauthorised
	}
	sig, err := base64.StdEncoding.DecodeString(params["oauth_signature"])
	if err != nil || params["oauth_signature_method"] != "RSA-SHA256" || params["oauth_consumer_key"] != consumerKey ||
		params["oauth_nonce"] == "" {
		return "", ErrUnauthorised
	}
	if subtle.ConstantTimeCompare([]byte(params["oauth_body_hash"]), []byte(bodyHash(body))) != 1 {
		return "", ErrUnauthorised
	}
	ts, err := strconv.ParseInt(params["oauth_timestamp"], 10, 64)
	if err != nil {
		return "", ErrUnauthorised
	}
	if d := now.Sub(time.Unix(ts, 0)); d > skew || d < -skew {
		return "", ErrUnauthorised
	}
	delete(params, "oauth_signature")
	base, err := BaseString(method, rawURL, params)
	if err != nil {
		return "", ErrUnauthorised
	}
	digest := sha256.Sum256([]byte(base))
	if rsa.VerifyPKCS1v15(pub, crypto.SHA256, digest[:], sig) != nil {
		return "", ErrUnauthorised
	}
	return params["oauth_nonce"], nil
}

// BaseString is the RFC 5849 section 3.4.1 signature base string: the method, the base URI
// and the sorted, encoded parameters (the OAuth ones plus the URL's query).
func BaseString(method, rawURL string, oauth map[string]string) (string, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return "", err
	}
	host := strings.ToLower(u.Hostname())
	if port := u.Port(); port != "" && !(u.Scheme == "http" && port == "80") && !(u.Scheme == "https" && port == "443") {
		host += ":" + port
	}
	baseURI := strings.ToLower(u.Scheme) + "://" + host + u.EscapedPath()
	type pair struct{ k, v string }
	var pairs []pair
	for k, vs := range u.Query() {
		for _, v := range vs {
			pairs = append(pairs, pair{encode(k), encode(v)})
		}
	}
	for k, v := range oauth {
		pairs = append(pairs, pair{encode(k), encode(v)})
	}
	// Sorted by encoded name, then by encoded value (RFC 5849 section 3.4.1.3.2).
	sort.Slice(pairs, func(i, j int) bool {
		if pairs[i].k != pairs[j].k {
			return pairs[i].k < pairs[j].k
		}
		return pairs[i].v < pairs[j].v
	})
	joined := make([]string, len(pairs))
	for i, p := range pairs {
		joined[i] = p.k + "=" + p.v
	}
	return strings.ToUpper(method) + "&" + encode(baseURI) + "&" + encode(strings.Join(joined, "&")), nil
}

func bodyHash(body []byte) string {
	h := sha256.Sum256(body)
	return base64.StdEncoding.EncodeToString(h[:])
}

// encode is RFC 3986 percent-encoding: everything but unreserved characters.
func encode(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		if ('A' <= c && c <= 'Z') || ('a' <= c && c <= 'z') || ('0' <= c && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~' {
			b.WriteByte(c)
		} else {
			fmt.Fprintf(&b, "%%%02X", c)
		}
	}
	return b.String()
}

func parseHeader(h string) (map[string]string, error) {
	rest, ok := strings.CutPrefix(h, "OAuth ")
	if !ok {
		return nil, ErrUnauthorised
	}
	out := map[string]string{}
	for _, part := range strings.Split(rest, ",") {
		k, v, ok := strings.Cut(strings.TrimSpace(part), "=")
		if !ok || len(v) < 2 || v[0] != '"' || v[len(v)-1] != '"' {
			return nil, ErrUnauthorised
		}
		dec, err := url.PathUnescape(v[1 : len(v)-1])
		if err != nil {
			return nil, ErrUnauthorised
		}
		out[k] = dec
	}
	return out, nil
}
