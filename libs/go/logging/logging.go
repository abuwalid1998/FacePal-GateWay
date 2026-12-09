// Package logging gives Go services JSON logs that mask the fields and patterns listed in
// platform/logging/mask.yaml (kept in step by TestMaskListMatchesPlatformFile).
package logging

import (
	"context"
	"io"
	"log/slog"
	"regexp"
)

// MaskedFields must equal `fields` in platform/logging/mask.yaml.
var MaskedFields = []string{
	"authorization", "access_token", "refresh_token", "token", "client_secret", "secret",
	"password", "signature", "approval", "approval_jws", "jws", "instruction_jwt", "nonce",
	"account_ref", "source_account_ref", "fpid_bank_ref", "account_refs",
	"customer_ref", "reference", "merchant_iban", "iban", "phone",
	"email", "name", "customer_name", "card_number", "pan", "liveness_evidence",
}

// MaskedPatterns must equal `patterns` in platform/logging/mask.yaml.
var MaskedPatterns = []string{
	`eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}`,
	`\b[0-9]{13,19}\b`,
}

const mask = "****"

type traceKey struct{}

// WithTrace returns a context carrying a trace ID that every log line will include.
func WithTrace(ctx context.Context, traceID string) context.Context {
	return context.WithValue(ctx, traceKey{}, traceID)
}

// TraceID returns the trace ID in ctx, or "".
func TraceID(ctx context.Context) string {
	v, _ := ctx.Value(traceKey{}).(string)
	return v
}

type handler struct {
	inner    slog.Handler
	fields   map[string]bool
	patterns []*regexp.Regexp
}

// New returns a JSON logger for service that masks sensitive data.
func New(w io.Writer, service string) *slog.Logger {
	h := &handler{inner: slog.NewJSONHandler(w, &slog.HandlerOptions{ReplaceAttr: nil}), fields: map[string]bool{}}
	for _, f := range MaskedFields {
		h.fields[f] = true
	}
	for _, p := range MaskedPatterns {
		h.patterns = append(h.patterns, regexp.MustCompile(p))
	}
	return slog.New(h).With("service", service)
}

func (h *handler) Enabled(ctx context.Context, l slog.Level) bool { return h.inner.Enabled(ctx, l) }

func (h *handler) Handle(ctx context.Context, r slog.Record) error {
	nr := slog.NewRecord(r.Time, r.Level, h.maskString(r.Message), r.PC)
	if id := TraceID(ctx); id != "" {
		nr.AddAttrs(slog.String("trace_id", id))
	}
	r.Attrs(func(a slog.Attr) bool {
		nr.AddAttrs(h.maskAttr(a))
		return true
	})
	return h.inner.Handle(ctx, nr)
}

func (h *handler) WithAttrs(as []slog.Attr) slog.Handler {
	masked := make([]slog.Attr, len(as))
	for i, a := range as {
		masked[i] = h.maskAttr(a)
	}
	return &handler{inner: h.inner.WithAttrs(masked), fields: h.fields, patterns: h.patterns}
}

func (h *handler) WithGroup(name string) slog.Handler {
	return &handler{inner: h.inner.WithGroup(name), fields: h.fields, patterns: h.patterns}
}

func (h *handler) maskAttr(a slog.Attr) slog.Attr {
	if h.fields[a.Key] {
		return slog.String(a.Key, mask)
	}
	switch a.Value.Kind() {
	case slog.KindString:
		return slog.String(a.Key, h.maskString(a.Value.String()))
	case slog.KindGroup:
		g := a.Value.Group()
		out := make([]any, 0, len(g))
		for _, x := range g {
			out = append(out, h.maskAttr(x))
		}
		return slog.Group(a.Key, out...)
	}
	return a
}

func (h *handler) maskString(s string) string {
	for _, p := range h.patterns {
		s = p.ReplaceAllString(s, mask)
	}
	return s
}
