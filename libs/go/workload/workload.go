package workload

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

// The files spiffe-helper writes (ADR-0052), and the local stack's trust domain.
const (
	CertFile         = "svid.pem"
	KeyFile          = "svid_key.pem"
	BundleFile       = "bundle.pem"
	LocalTrustDomain = "facepal.local"
)

// Workload is this service's identity. A nil *Workload means workload TLS is off: servers are
// plain HTTP, Authorize lets every request through and clients are plain, as before ADR-0052.
type Workload struct {
	Self        ID
	Callers     *Callers
	TestCallers map[ID]bool
	Log         *slog.Logger
	src         *source
}

// FromEnv builds the workload from WORKLOAD_TLS_DIR and WORKLOAD_TEST_CALLERS; nil when the
// directory is not set.
func FromEnv(getenv func(string) string) (*Workload, error) {
	dir := strings.TrimSpace(getenv("WORKLOAD_TLS_DIR"))
	if dir == "" {
		return nil, nil
	}
	callers, err := LoadCallers()
	if err != nil {
		return nil, err
	}
	var tests []ID
	for _, s := range strings.Split(getenv("WORKLOAD_TEST_CALLERS"), ",") {
		if s = strings.TrimSpace(s); s == "" {
			continue
		}
		id, ok := ParseID(s)
		if !ok {
			return nil, fmt.Errorf("WORKLOAD_TEST_CALLERS: not a SPIFFE ID: %s", s)
		}
		tests = append(tests, id)
	}
	return New(dir, callers, tests)
}

// New reads the SVID in dir. Test callers are refused outside the local trust domain.
func New(dir string, callers *Callers, testCallers []ID) (*Workload, error) {
	src := &source{dir: dir}
	cert, _, err := src.current()
	if err != nil {
		return nil, err
	}
	self, ok := IDOf(cert.Leaf)
	if !ok {
		return nil, fmt.Errorf("%s carries no SPIFFE ID", CertFile)
	}
	src.self = self
	if len(testCallers) > 0 && self.TrustDomain != LocalTrustDomain {
		return nil, fmt.Errorf("WORKLOAD_TEST_CALLERS is for trust domain %s only (ADR-0052)", LocalTrustDomain)
	}
	w := &Workload{Self: self, Callers: callers, TestCallers: map[ID]bool{}, Log: slog.Default(), src: src}
	for _, id := range testCallers {
		w.TestCallers[id] = true
	}
	return w, nil
}

// Enabled says whether workload TLS is on.
func (w *Workload) Enabled() bool { return w != nil }

// source reads the SVID files again when they change; a half-written rotation keeps the old pair.
type source struct {
	dir     string
	self    ID
	mu      sync.Mutex
	checked time.Time
	stamp   string
	cert    *tls.Certificate
	pool    *x509.CertPool
}

func (s *source) current() (*tls.Certificate, *x509.CertPool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cert != nil && time.Since(s.checked) < 200*time.Millisecond {
		return s.cert, s.pool, nil
	}
	s.checked = time.Now()
	var stamp strings.Builder
	for _, f := range []string{CertFile, KeyFile, BundleFile} {
		fi, err := os.Stat(filepath.Join(s.dir, f))
		if err != nil {
			return s.keep(err)
		}
		fmt.Fprintf(&stamp, "%d/%d;", fi.ModTime().UnixNano(), fi.Size())
	}
	if s.cert != nil && stamp.String() == s.stamp {
		return s.cert, s.pool, nil
	}
	cert, err := tls.LoadX509KeyPair(filepath.Join(s.dir, CertFile), filepath.Join(s.dir, KeyFile))
	if err != nil {
		return s.keep(err)
	}
	bundle, err := os.ReadFile(filepath.Join(s.dir, BundleFile))
	if err != nil {
		return s.keep(err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(bundle) {
		return s.keep(errors.New("bundle.pem holds no certificate"))
	}
	if id, ok := IDOf(cert.Leaf); !ok || (s.self != ID{} && id != s.self) {
		return s.keep(fmt.Errorf("%s is not this workload's SVID", CertFile))
	}
	s.cert, s.pool, s.stamp = &cert, pool, stamp.String()
	return s.cert, s.pool, nil
}

func (s *source) keep(err error) (*tls.Certificate, *x509.CertPool, error) {
	if s.cert != nil {
		return s.cert, s.pool, nil
	}
	return nil, nil, fmt.Errorf("workload SVID: %w", err)
}

// verify checks a peer's chain against the current bundle and returns its SPIFFE ID.
func (w *Workload) verify(raw [][]byte) (ID, error) {
	_, pool, err := w.src.current()
	if err != nil {
		return ID{}, err
	}
	if len(raw) == 0 {
		return ID{}, errors.New("no certificate")
	}
	certs := make([]*x509.Certificate, len(raw))
	for i, b := range raw {
		if certs[i], err = x509.ParseCertificate(b); err != nil {
			return ID{}, err
		}
	}
	inter := x509.NewCertPool()
	for _, c := range certs[1:] {
		inter.AddCert(c)
	}
	leaf := certs[0]
	if leaf.IsCA {
		return ID{}, errors.New("an SVID is not a CA")
	}
	if _, err := leaf.Verify(x509.VerifyOptions{Roots: pool, Intermediates: inter,
		KeyUsages: []x509.ExtKeyUsage{x509.ExtKeyUsageAny}}); err != nil {
		return ID{}, err
	}
	id, ok := IDOf(leaf)
	if !ok {
		return ID{}, errors.New("certificate carries no SPIFFE ID")
	}
	return id, nil
}

// ServerTLS is the API port's TLS: 1.3 only, a client SVID from this trust domain required.
func (w *Workload) ServerTLS() *tls.Config {
	return &tls.Config{
		MinVersion: tls.VersionTLS13,
		ClientAuth: tls.RequireAnyClientCert,
		GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
			c, _, err := w.src.current()
			return c, err
		},
		VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			id, err := w.verify(raw)
			if err == nil && id.TrustDomain != w.Self.TrustDomain {
				err = fmt.Errorf("client %s is not in trust domain %s", id, w.Self.TrustDomain)
			}
			return err
		},
	}
}

// Serve runs the API server: TLS with workload TLS on, plain HTTP otherwise.
func (w *Workload) Serve(srv *http.Server) error {
	if !w.Enabled() {
		return srv.ListenAndServe()
	}
	srv.TLSConfig = w.ServerTLS()
	return srv.ListenAndServeTLS("", "")
}

// Authorize answers a request only when contracts/callers.yaml names its caller for the path:
// 401 CALLER_NOT_IDENTIFIED, 400 INVALID_PATH or 403 CALLER_NOT_ALLOWED otherwise. Wrap the API
// handler only; the management port stays plain.
func (w *Workload) Authorize(next http.Handler) http.Handler {
	if !w.Enabled() {
		return next
	}
	return http.HandlerFunc(func(rw http.ResponseWriter, r *http.Request) {
		var caller ID
		ok := false
		if r.TLS != nil && len(r.TLS.PeerCertificates) > 0 {
			caller, ok = IDOf(r.TLS.PeerCertificates[0])
		}
		path := r.URL.Path
		switch {
		case !ok:
			httpkit.Problem(rw, http.StatusUnauthorized, "CALLER_NOT_IDENTIFIED", "a workload certificate with a SPIFFE ID is needed")
		case !normal(path):
			httpkit.Problem(rw, http.StatusBadRequest, "INVALID_PATH", "the path is not in normal form")
		case w.Callers.Allows(w.Self, path, caller),
			w.TestCallers[caller] && w.Callers.Listed(w.Self, path):
			next.ServeHTTP(rw, r)
		default:
			w.Log.WarnContext(r.Context(), "refused caller", "caller", caller.String(), "method", r.Method, "path", path)
			httpkit.Problem(rw, http.StatusForbidden, "CALLER_NOT_ALLOWED", "this workload may not call this path")
		}
	})
}

func normal(path string) bool {
	if !strings.HasPrefix(path, "/") || strings.Contains(path, "//") || strings.Contains(path, ";") {
		return false
	}
	for _, s := range strings.Split(path, "/") {
		if s == "." || s == ".." {
			return false
		}
	}
	return true
}

// IDFor is the SPIFFE ID svc has as seen from this workload: its own cell for a cell service
// (callers outside a cell name the cell with IDIn), otherwise the pci or edge namespace.
func (w *Workload) IDFor(svc string) (ID, error) {
	zone, ok := w.Callers.Zone(svc)
	if !ok {
		return ID{}, fmt.Errorf("%s is not in contracts/callers.yaml", svc)
	}
	if zone == "cell" {
		if !cellNS.MatchString(w.Self.Namespace) {
			return ID{}, fmt.Errorf("%s is in a cell: name the cell with IDIn", svc)
		}
		return w.IDIn(svc, w.Self.Namespace)
	}
	return w.IDIn(svc, zone)
}

// IDIn is svc's SPIFFE ID in namespace ns.
func (w *Workload) IDIn(svc, ns string) (ID, error) {
	zone, ok := w.Callers.Zone(svc)
	switch {
	case !ok:
		return ID{}, fmt.Errorf("%s is not in contracts/callers.yaml", svc)
	case zone == "cell" && !cellNS.MatchString(ns), zone != "cell" && ns != zone:
		return ID{}, fmt.Errorf("%s does not run in namespace %q", svc, ns)
	}
	return ID{w.Self.TrustDomain, ns, svc}, nil
}

// clientTLS presents this workload's SVID and accepts only expected as the server. SVIDs carry
// no host names, so the SPIFFE ID check takes the place of the host name check.
func (w *Workload) clientTLS(expected ID) *tls.Config {
	return &tls.Config{
		MinVersion:         tls.VersionTLS13,
		InsecureSkipVerify: true, //nolint:gosec // VerifyPeerCertificate checks the chain and the SPIFFE ID
		GetClientCertificate: func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
			c, _, err := w.src.current()
			return c, err
		},
		VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
			id, err := w.verify(raw)
			if err == nil && id != expected {
				err = fmt.Errorf("server is %s, expected %s", id, expected)
			}
			return err
		},
	}
}

// TransportTo picks the expected server for each request (a router sends to many services).
// With workload TLS the URL must be https. Without it, it is a plain transport.
func (w *Workload) TransportTo(expect func(*http.Request) (ID, error)) http.RoundTripper {
	base := http.DefaultTransport.(*http.Transport)
	if !w.Enabled() {
		return base.Clone()
	}
	return &idTransport{w: w, expect: expect, base: base}
}

// Transport is TransportTo for one service, as IDFor names it.
func (w *Workload) Transport(svc string) (http.RoundTripper, error) {
	if !w.Enabled() {
		return w.TransportTo(nil), nil
	}
	id, err := w.IDFor(svc)
	if err != nil {
		return nil, err
	}
	return w.TransportTo(func(*http.Request) (ID, error) { return id, nil }), nil
}

// Client is an *http.Client for svc with the given timeout.
func (w *Workload) Client(svc string, timeout time.Duration) (*http.Client, error) {
	t, err := w.Transport(svc)
	if err != nil {
		return nil, err
	}
	return &http.Client{Transport: t, Timeout: timeout}, nil
}

const idlePerService = 64

type idTransport struct {
	w      *Workload
	expect func(*http.Request) (ID, error)
	base   *http.Transport
	byID   sync.Map // ID -> *http.Transport
}

func (t *idTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	if r.URL.Scheme != "https" {
		return nil, fmt.Errorf("workload TLS needs an https URL, not %s (ADR-0052)", r.URL.Scheme)
	}
	id, err := t.expect(r)
	if err != nil {
		return nil, err
	}
	tr, ok := t.byID.Load(id)
	if !ok {
		c := t.base.Clone()
		c.TLSClientConfig = t.w.clientTLS(id)
		// A router or gateway sends much of its traffic to one service: keep its connections,
		// since every new one costs a mutual TLS handshake (the default keeps two).
		c.MaxIdleConnsPerHost = idlePerService
		tr, _ = t.byID.LoadOrStore(id, c)
	}
	return tr.(*http.Transport).RoundTrip(r)
}

type serverKey struct{}

// WithServer names the server a request made with ContextTransport must reach.
func WithServer(ctx context.Context, id ID) context.Context {
	return context.WithValue(ctx, serverKey{}, id)
}

// ContextTransport takes the expected server from each request's context (WithServer); a request
// without one is not sent. For proxies that pick the service per request.
func (w *Workload) ContextTransport() http.RoundTripper {
	return w.TransportTo(func(r *http.Request) (ID, error) {
		id, ok := r.Context().Value(serverKey{}).(ID)
		if !ok {
			return ID{}, errors.New("no expected server for this request (workload.WithServer)")
		}
		return id, nil
	})
}
