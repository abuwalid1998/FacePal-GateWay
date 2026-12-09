package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/httpkit"
)

// Event is one gateway event on the dashboard's live stream (N.3).
type Event struct {
	ID, Tenant, Type string
	Data             []byte // the event JSON, one line
}

// Hub fans events out to the stream connections of each bank and keeps the last few per bank,
// so a dashboard that reconnects with Last-Event-ID misses nothing.
type Hub struct {
	Keep int // events kept per bank for replay

	mu     sync.Mutex
	recent map[string][]Event
	subs   map[string]map[*subscriber]struct{}
}

type subscriber struct {
	ch     chan Event
	closed bool
}

func NewHub(keep int) *Hub {
	return &Hub{Keep: keep, recent: map[string][]Event{}, subs: map[string]map[*subscriber]struct{}{}}
}

// Publish adds an event. A subscriber that cannot keep up is disconnected; it reconnects with
// Last-Event-ID and replays from the buffer instead of slowing everyone down.
func (h *Hub) Publish(e Event) {
	h.mu.Lock()
	defer h.mu.Unlock()
	r := append(h.recent[e.Tenant], e)
	if len(r) > h.Keep {
		r = append([]Event(nil), r[len(r)-h.Keep:]...)
	}
	h.recent[e.Tenant] = r
	for s := range h.subs[e.Tenant] {
		select {
		case s.ch <- e:
		default:
			h.drop(e.Tenant, s)
		}
	}
}

func (h *Hub) drop(tenant string, s *subscriber) {
	if !s.closed {
		s.closed = true
		close(s.ch)
	}
	delete(h.subs[tenant], s)
}

// Subscribe returns what the client missed after lastID (found is false if lastID is no
// longer in the buffer: the client must reload) and a channel for what comes next.
func (h *Hub) Subscribe(tenant, lastID string) (replay []Event, found bool, s *subscriber, cancel func()) {
	h.mu.Lock()
	defer h.mu.Unlock()
	found = lastID == ""
	if lastID != "" {
		for i, e := range h.recent[tenant] {
			if e.ID == lastID {
				replay, found = append(replay, h.recent[tenant][i+1:]...), true
				break
			}
		}
	}
	s = &subscriber{ch: make(chan Event, 256)}
	if h.subs[tenant] == nil {
		h.subs[tenant] = map[*subscriber]struct{}{}
	}
	h.subs[tenant][s] = struct{}{}
	return replay, found, s, func() {
		h.mu.Lock()
		defer h.mu.Unlock()
		h.drop(tenant, s)
	}
}

// Stream serves gateway-v1 streamEvents for the bank the cell router named. Each response ends
// after StreamFor (under every proxy's request timeout); the browser's EventSource reconnects
// with Last-Event-ID and continues where it stopped.
type Stream struct {
	Hub       *Hub
	StreamFor time.Duration
	Heartbeat time.Duration
}

func (st *Stream) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	tenant := r.Header.Get("X-FacePal-Tenant")
	if !tenantID.MatchString(tenant) {
		httpkit.Problem(w, http.StatusBadRequest, "TENANT_REQUIRED", "X-FacePal-Tenant is set by the cell router")
		return
	}
	flusher, ok := w.(http.Flusher)
	if !ok {
		httpkit.Problem(w, http.StatusInternalServerError, "STREAMING_UNSUPPORTED", "cannot stream")
		return
	}
	replay, found, sub, cancel := st.Hub.Subscribe(tenant, strings.TrimSpace(r.Header.Get("Last-Event-ID")))
	defer cancel()
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)
	var buf bytes.Buffer
	buf.WriteString("retry: 1000\n\n")
	if !found {
		buf.WriteString("event: reset\ndata: {}\n\n") // too far behind: reload, then follow the stream
	}
	for _, e := range replay {
		writeEvent(&buf, e)
	}
	if _, err := w.Write(buf.Bytes()); err != nil {
		return
	}
	flusher.Flush()
	end := time.NewTimer(st.StreamFor)
	defer end.Stop()
	beat := time.NewTicker(st.Heartbeat)
	defer beat.Stop()
	for {
		buf.Reset()
		select {
		case <-r.Context().Done():
			return
		case <-end.C:
			return
		case <-beat.C:
			buf.WriteString(": keep-alive\n\n")
		case e, open := <-sub.ch:
			if !open {
				return
			}
			writeEvent(&buf, e)
		}
		if _, err := w.Write(buf.Bytes()); err != nil {
			return
		}
		flusher.Flush()
	}
}

func writeEvent(b *bytes.Buffer, e Event) {
	var one bytes.Buffer
	if json.Compact(&one, e.Data) != nil {
		return
	}
	fmt.Fprintf(b, "id: %s\nevent: %s\ndata: %s\n\n", oneLine(e.ID), oneLine(e.Type), one.Bytes())
}

func oneLine(s string) string { return strings.NewReplacer("\n", "", "\r", "").Replace(s) }
