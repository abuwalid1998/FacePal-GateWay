package main

import (
	"bufio"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

// echo is a stand-in database: it answers every line with the line and a tag.
func echo(t *testing.T, tag string) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				r := bufio.NewReader(c)
				for {
					line, err := r.ReadString('\n')
					if err != nil {
						return
					}
					_, _ = io.WriteString(c, tag+":"+line)
				}
			}()
		}
	}()
	return l.Addr().String()
}

func start(t *testing.T, target string) (*Proxy, string) {
	t.Helper()
	p := New(target)
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	go p.Serve(l)
	return p, l.Addr().String()
}

func ask(t *testing.T, c net.Conn, r *bufio.Reader, q string) (string, time.Duration) {
	t.Helper()
	began := time.Now()
	if _, err := io.WriteString(c, q+"\n"); err != nil {
		t.Fatal(err)
	}
	_ = c.SetReadDeadline(time.Now().Add(5 * time.Second))
	a, err := r.ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	return strings.TrimSpace(a), time.Since(began)
}

func TestW3ProxyPassesTrafficAndCountsRoundTrips(t *testing.T) {
	p, addr := start(t, echo(t, "a"))
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	r := bufio.NewReader(c)
	for _, q := range []string{"one", "two", "three"} {
		if a, _ := ask(t, c, r, q); a != "a:"+q {
			t.Fatalf("got %q", a)
		}
	}
	if n := p.Stats().ClientWrites; n != 3 {
		t.Fatalf("client writes %d, want 3", n)
	}
}

// ADR-0003's open point: what a round trip between database locations costs. The proxy adds
// the delay to every round trip: half on the way there, half on the way back.
func TestW3ProxyAddsTheRoundTripDelay(t *testing.T) {
	p, addr := start(t, echo(t, "a"))
	c, _ := net.Dial("tcp", addr)
	defer c.Close()
	r := bufio.NewReader(c)
	_, base := ask(t, c, r, "warm")
	p.SetDelay(40 * time.Millisecond)
	_, slow := ask(t, c, r, "slow")
	if slow < 40*time.Millisecond || slow > base+200*time.Millisecond {
		t.Fatalf("round trip %v with 40 ms added (base %v)", slow, base)
	}
	p.SetDelay(0)
	if _, fast := ask(t, c, r, "fast"); fast > 30*time.Millisecond {
		t.Fatalf("round trip %v after the delay was removed", fast)
	}
}

// Failover: the proxy is the database's one address, as a service name is in a cluster. Pointing
// it at the promoted standby closes every open connection, so pools reconnect to the new primary.
func TestW3ProxySwitchesTargetAndClosesOldConnections(t *testing.T) {
	p, addr := start(t, echo(t, "a"))
	old, _ := net.Dial("tcp", addr)
	defer old.Close()
	r := bufio.NewReader(old)
	if a, _ := ask(t, old, r, "x"); a != "a:x" {
		t.Fatalf("got %q", a)
	}
	p.SetTarget(echo(t, "b"))
	_ = old.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, err := r.ReadString('\n'); err == nil {
		t.Fatal("the old connection is still open")
	}
	c, _ := net.Dial("tcp", addr)
	defer c.Close()
	if a, _ := ask(t, c, bufio.NewReader(c), "y"); a != "b:y" {
		t.Fatalf("new connection went to %q", a)
	}
}

func TestW3ProxyAdminSetsDelayAndTarget(t *testing.T) {
	p := New("127.0.0.1:1")
	h := httptest.NewServer(p.Admin())
	defer h.Close()
	post := func(q string) int {
		resp, err := http.Post(h.URL+q, "text/plain", nil)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	if s := post("/delay?ms=5"); s != http.StatusNoContent || p.Delay() != 5*time.Millisecond {
		t.Fatalf("delay: %d %v", s, p.Delay())
	}
	if s := post("/target?addr=127.0.0.1:2"); s != http.StatusNoContent || p.Target() != "127.0.0.1:2" {
		t.Fatalf("target: %d %v", s, p.Target())
	}
	if s := post("/delay?ms=-1"); s != http.StatusBadRequest {
		t.Fatalf("negative delay: %d", s)
	}
	if s := post("/target?addr=nonsense"); s != http.StatusBadRequest {
		t.Fatalf("bad target: %d", s)
	}
	resp, err := http.Get(h.URL + "/stats")
	if err != nil || resp.StatusCode != http.StatusOK {
		t.Fatalf("stats: %v %v", err, resp)
	}
	_ = resp.Body.Close()
}

// chunky answers every line in parts separate writes apart, as a server sends a reply with
// many rows.
func chunky(t *testing.T, parts int) string {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = l.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				r := bufio.NewReader(c)
				for {
					if _, err := r.ReadString('\n'); err != nil {
						return
					}
					for i := 1; i < parts; i++ {
						_, _ = io.WriteString(c, "row,")
						time.Sleep(2 * time.Millisecond)
					}
					_, _ = io.WriteString(c, "end\n")
				}
			}()
		}
	}()
	return l.Addr().String()
}

// A link adds its delay once to every byte, however the reply is split: a reply in ten parts
// must not wait ten times.
func TestW3ProxyDelaysAReplyInPartsOnce(t *testing.T) {
	p, addr := start(t, chunky(t, 10))
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	r := bufio.NewReader(c)
	_, plain := ask(t, c, r, "q")
	p.SetDelay(40 * time.Millisecond)
	a, slow := ask(t, c, r, "q")
	if !strings.HasSuffix(a, "end") {
		t.Fatalf("got %q", a)
	}
	if added := slow - plain; added < 35*time.Millisecond || added > 52*time.Millisecond {
		t.Fatalf("a 40 ms round trip added %v to a reply in ten parts (plain %v)", added, plain)
	}
}

// A sleep on Linux lasts at least about a millisecond, so a 1 ms round trip (half each way) must
// not become two: the added time stays close to what was asked, and the proxy reports what it
// really held.
func TestW3ProxyHoldsSubMillisecondDelaysPrecisely(t *testing.T) {
	p, addr := start(t, echo(t, "a"))
	c, err := net.Dial("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	r := bufio.NewReader(c)
	const n = 200
	mean := func() time.Duration {
		var total time.Duration
		for i := 0; i < n; i++ {
			_, took := ask(t, c, r, "q")
			total += took
		}
		return total / n
	}
	plain := mean()
	p.SetDelay(time.Millisecond)
	added := mean() - plain
	if added < 800*time.Microsecond || added > 1600*time.Microsecond {
		t.Fatalf("a 1 ms round trip added %v on average", added)
	}
	if held := p.Stats().HeldRoundTripMS; held < 0.9 || held > 1.5 {
		t.Fatalf("the proxy reports %.2f ms held a round trip", held)
	}
}
