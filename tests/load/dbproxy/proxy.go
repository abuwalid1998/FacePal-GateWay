// Command dbproxy stands between the local stack's services and PostgreSQL for the stage W
// database drills (W.3, ADR-0051). It adds a delay to every round trip, to show what the distance
// between database locations costs a payment (ADR-0003's open point), and it can be pointed at
// another server, closing every open connection, as a cluster's service address moves to a
// promoted standby in a failover.
//
//	dbproxy -listen 127.0.0.1:55432 -target 127.0.0.1:55442 -admin 127.0.0.1:55499
//	curl -X POST 'http://127.0.0.1:55499/delay?ms=2'      every round trip 2 ms longer
//	curl -X POST 'http://127.0.0.1:55499/target?addr=127.0.0.1:55452'
//	curl http://127.0.0.1:55499/stats
//
// It copies bytes and never reads them: no query or row is logged.
package main

import (
	"encoding/json"
	"net"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// Proxy forwards TCP connections to a target that can change.
type Proxy struct {
	mu     sync.Mutex
	target string
	conns  map[net.Conn]struct{}
	delay  atomic.Int64 // added to each round trip, in nanoseconds
	writes atomic.Int64 // client writes forwarded: about one per round trip
	opened atomic.Int64
	held   [2]holding // what each direction really held since the delay was set
}

// holding adds up the time chunks were held in one direction.
type holding struct{ nanos, chunks atomic.Int64 }

func (h *holding) add(d time.Duration) { h.nanos.Add(int64(d)); h.chunks.Add(1) }

func (h *holding) mean() time.Duration {
	if n := h.chunks.Load(); n > 0 {
		return time.Duration(h.nanos.Load() / n)
	}
	return 0
}

func (h *holding) reset() { h.nanos.Store(0); h.chunks.Store(0) }

const (
	toServer = iota
	toClient
)

// Stats are the proxy's counters.
type Stats struct {
	Target  string  `json:"target"`
	DelayMS float64 `json:"delay_ms"`
	// HeldRoundTripMS is the round trip really added since the delay was set: the mean hold
	// towards the server plus the mean hold back.
	HeldRoundTripMS float64 `json:"held_round_trip_ms"`
	ClientWrites    int64   `json:"client_writes"`
	Connections     int64   `json:"connections_opened"`
	Open            int     `json:"connections_open"`
}

func New(target string) *Proxy { return &Proxy{target: target, conns: map[net.Conn]struct{}{}} }

func (p *Proxy) Target() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.target
}

func (p *Proxy) Delay() time.Duration { return time.Duration(p.delay.Load()) }

func (p *Proxy) SetDelay(d time.Duration) {
	p.delay.Store(int64(d))
	p.held[toServer].reset()
	p.held[toClient].reset()
}

// SetTarget sends new connections to addr and closes every open one.
func (p *Proxy) SetTarget(addr string) {
	p.mu.Lock()
	p.target = addr
	open := p.conns
	p.conns = map[net.Conn]struct{}{}
	p.mu.Unlock()
	for c := range open {
		_ = c.Close()
	}
}

func (p *Proxy) Stats() Stats {
	p.mu.Lock()
	defer p.mu.Unlock()
	ms := func(d time.Duration) float64 { return float64(d) / float64(time.Millisecond) }
	return Stats{Target: p.target, DelayMS: ms(p.Delay()),
		HeldRoundTripMS: ms(p.held[toServer].mean() + p.held[toClient].mean()),
		ClientWrites:    p.writes.Load(), Connections: p.opened.Load(), Open: len(p.conns) / 2}
}

// Serve accepts connections until l is closed.
func (p *Proxy) Serve(l net.Listener) {
	for {
		client, err := l.Accept()
		if err != nil {
			return
		}
		go p.handle(client)
	}
}

func (p *Proxy) handle(client net.Conn) {
	server, err := net.DialTimeout("tcp", p.Target(), 5*time.Second)
	if err != nil {
		_ = client.Close()
		return
	}
	p.mu.Lock()
	p.conns[client], p.conns[server] = struct{}{}, struct{}{}
	p.mu.Unlock()
	p.opened.Add(1)
	done := make(chan struct{}, 2)
	go func() { p.pump(server, client, &p.writes, &p.held[toServer]); done <- struct{}{} }()
	go func() { p.pump(client, server, nil, &p.held[toClient]); done <- struct{}{} }()
	<-done
	_ = client.Close()
	_ = server.Close()
	<-done
	p.mu.Lock()
	delete(p.conns, client)
	delete(p.conns, server)
	p.mu.Unlock()
}

// pump copies src to dst as a link with one-way delay half the round trip: every chunk is
// delivered half the delay after it arrived, so a reply in many parts waits once, as on a wire,
// not once per part.
func (p *Proxy) pump(dst, src net.Conn, count *atomic.Int64, held *holding) {
	type chunk struct {
		data     []byte
		arrived  time.Time
		due      time.Time
		delaying bool
	}
	line := make(chan chunk, 1024)
	go func() {
		defer close(line)
		buf := make([]byte, 64<<10)
		for {
			n, err := src.Read(buf)
			if n > 0 {
				if count != nil {
					count.Add(1)
				}
				now, d := time.Now(), p.Delay()
				line <- chunk{append([]byte(nil), buf[:n]...), now, now.Add(d / 2), d > 0}
			}
			if err != nil { // io.EOF or a closed connection
				return
			}
		}
	}()
	for c := range line {
		if c.delaying {
			holdUntil(c.due)
			held.add(time.Since(c.arrived))
		}
		if _, err := dst.Write(c.data); err != nil {
			_ = src.Close() // stops the reader; the line drains and closes
			for range line {
			}
			return
		}
	}
}

// Admin serves POST /delay?ms=, POST /target?addr= and GET /stats.
func (p *Proxy) Admin() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /delay", func(w http.ResponseWriter, r *http.Request) {
		ms, err := strconv.ParseFloat(r.URL.Query().Get("ms"), 64)
		if err != nil || ms < 0 || ms > 1000 {
			http.Error(w, "ms: 0 to 1000", http.StatusBadRequest)
			return
		}
		p.SetDelay(time.Duration(ms * float64(time.Millisecond)))
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("POST /target", func(w http.ResponseWriter, r *http.Request) {
		addr := r.URL.Query().Get("addr")
		host, port, err := net.SplitHostPort(addr)
		if _, perr := strconv.Atoi(port); err != nil || perr != nil || host == "" {
			http.Error(w, "addr: host:port", http.StatusBadRequest)
			return
		}
		p.SetTarget(addr)
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("GET /stats", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(p.Stats())
	})
	return mux
}

// holdUntil returns at due. A Go sleep lasts at least about a millisecond on Linux, which would
// double a 1 ms round trip; nanosleep blocks only this goroutine's thread and is accurate to
// about 0.1 ms.
func holdUntil(due time.Time) {
	left := time.Until(due)
	switch {
	case left <= 0:
	case left > 20*time.Millisecond:
		time.Sleep(left)
	default:
		ts := syscall.NsecToTimespec(int64(left))
		for syscall.Nanosleep(&ts, &ts) == syscall.EINTR {
		}
	}
}
