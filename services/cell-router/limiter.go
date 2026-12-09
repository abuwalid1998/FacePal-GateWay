package main

import (
	"math"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/tenants"
)

// Limiter is a token bucket per tenant. It is per router replica; the edge's Envoy local rate
// limit and the replica count bound the total (ADR-0012).
type Limiter struct {
	mu      sync.Mutex
	limits  map[string]tenants.RateLimits
	buckets map[string]*bucket
}

type bucket struct {
	tokens float64
	last   time.Time
}

func NewLimiter(ts []tenants.Tenant) *Limiter {
	l := &Limiter{limits: map[string]tenants.RateLimits{}, buckets: map[string]*bucket{}}
	for _, t := range ts {
		l.limits[t.ID] = t.RateLimits
	}
	return l
}

// Allow takes one token. When none is left it returns the whole seconds until one is.
func (l *Limiter) Allow(tenant string, now time.Time) (ok bool, retryAfter int) {
	l.mu.Lock()
	defer l.mu.Unlock()
	lim := l.limits[tenant]
	if lim.PerSecond <= 0 || lim.Burst <= 0 {
		return false, 60 // a tenant without limits is misconfigured: refuse, don't guess
	}
	b, found := l.buckets[tenant]
	if !found {
		b = &bucket{tokens: float64(lim.Burst), last: now}
		l.buckets[tenant] = b
	}
	if elapsed := now.Sub(b.last).Seconds(); elapsed > 0 {
		b.tokens = math.Min(float64(lim.Burst), b.tokens+elapsed*float64(lim.PerSecond))
		b.last = now
	}
	if b.tokens >= 1 {
		b.tokens--
		return true, 0
	}
	return false, int(math.Ceil((1 - b.tokens) / float64(lim.PerSecond)))
}
