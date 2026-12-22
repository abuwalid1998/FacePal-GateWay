package main

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

func frame(id string, at time.Time) string {
	return fmt.Sprintf("id: %s\ndata: {\"id\":\"%s\",\"occurred_at\":\"%s\"}\n\n", id, id, at.Format(time.RFC3339Nano))
}

func reader(now time.Time) *liveReader {
	return &liveReader{now: func() time.Time { return now }, since: now.Add(-time.Minute), seen: map[string]bool{}}
}

func Test_LM01_the_delay_is_from_the_event_to_its_arrival_and_each_event_counts_once(t *testing.T) {
	now := time.Now()
	l := reader(now)
	var b strings.Builder
	for i := 1; i <= 20; i++ {
		b.WriteString(frame(fmt.Sprintf("e%d", i), now.Add(-time.Duration(i)*100*time.Millisecond)))
	}
	b.WriteString(": keep-alive\n\nretry: 1000\n\n")
	b.WriteString(frame("e1", now.Add(-100*time.Millisecond)))
	if err := l.read(strings.NewReader(b.String())); err != nil {
		t.Fatal(err)
	}
	r := l.result(0, 2*time.Second)
	if r.Events != 20 || r.P50 != 1000 || r.P95 != 1900 || r.Max != 2000 || !r.WithinTarget {
		t.Fatalf("result: %+v", r)
	}
	if r := l.result(0, 1900*time.Millisecond); r.WithinTarget {
		t.Fatalf("p95 at the target is not under it: %+v", r)
	}
}

func Test_LM01_replayed_history_is_left_out_and_a_reset_is_counted(t *testing.T) {
	now := time.Now()
	l := reader(now)
	_ = l.read(strings.NewReader("event: reset\ndata: {}\n\n" + frame("old", now.Add(-time.Hour)) + frame("new", now)))
	if r := l.result(0, time.Second); r.Events != 1 || r.Resets != 1 {
		t.Fatalf("result: %+v", r)
	}
}

func Test_LM01_no_events_or_a_clock_that_is_behind_never_meets_the_target(t *testing.T) {
	now := time.Now()
	if r := reader(now).result(0, time.Second); r.WithinTarget {
		t.Fatalf("nothing was measured: %+v", r)
	}
	l := reader(now)
	_ = l.read(strings.NewReader(frame("future", now.Add(time.Second))))
	if r := l.result(0, time.Second); r.WithinTarget || r.ClockBehind != 1 {
		t.Fatalf("result: %+v", r)
	}
}

func Test_LM01_the_probe_reconnects_from_the_last_event_and_stops_when_refused(t *testing.T) {
	var mu sync.Mutex
	var asked []string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		asked = append(asked, r.Header.Get("Last-Event-ID"))
		call := len(asked)
		mu.Unlock()
		if r.Header.Get("Cookie") != "s=1" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if call < 3 {
			_, _ = w.Write([]byte(frame(fmt.Sprintf("e%d", call), time.Now())))
			return
		}
		<-r.Context().Done()
	}))
	defer srv.Close()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	l, reconnects, err := follow(ctx, srv.Client(), srv.URL, "s=1", time.Millisecond)
	mu.Lock()
	seen := slices.Clone(asked)
	mu.Unlock()
	if err != nil || len(l.delays) != 2 || reconnects != 1 && reconnects != 2 || seen[1] != "e1" || seen[2] != "e2" {
		t.Fatalf("delays %v, reconnects %d, asked %v, err %v", l, reconnects, seen, err)
	}
	if _, _, err := follow(context.Background(), srv.Client(), srv.URL, "", time.Millisecond); err == nil {
		t.Fatal("a refused stream must end the probe")
	}
}
