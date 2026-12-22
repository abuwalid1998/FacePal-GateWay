package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"os"
	"os/signal"
	"slices"
	"strings"
	"syscall"
	"time"
)

// Live is how long after it happened an event reached the dashboard's live monitor (4.12: under
// 2 s at p95). It is read from the bank dashboard's own stream, the one the browser listens to,
// so everything between the engine's commit and the staff member's screen is in it but drawing.
type Live struct {
	Events       int     `json:"events"`
	P50          float64 `json:"p50_ms"`
	P95          float64 `json:"p95_ms"`
	P99          float64 `json:"p99_ms"`
	Max          float64 `json:"max_ms"`
	Reconnects   int     `json:"reconnects"`
	Resets       int     `json:"resets"` // the stream had moved on too far to catch up
	ClockBehind  int     `json:"clock_behind"`
	TargetMS     int     `json:"target_ms"`
	WithinTarget bool    `json:"within_target"`
}

// liveReader follows the stream as EventSource does and keeps one delay per event; IDs are kept
// only to count an event once, and are never written anywhere.
type liveReader struct {
	now    func() time.Time
	since  time.Time
	seen   map[string]bool
	delays []float64
	last   string
	resets int
	behind int
}

func (l *liveReader) read(body io.Reader) error {
	sc := bufio.NewScanner(body)
	sc.Buffer(make([]byte, 0, 64<<10), 1<<20)
	var id, event, data string
	for sc.Scan() {
		line := sc.Text()
		switch {
		case line == "":
			l.frame(id, event, data)
			id, event, data = "", "", ""
		case strings.HasPrefix(line, "id:"):
			id = strings.TrimSpace(line[3:])
		case strings.HasPrefix(line, "event:"):
			event = strings.TrimSpace(line[6:])
		case strings.HasPrefix(line, "data:"):
			data += strings.TrimSpace(line[5:])
		}
	}
	return sc.Err()
}

func (l *liveReader) frame(id, event, data string) {
	if event == "reset" {
		l.resets++
		return
	}
	var e struct {
		At time.Time `json:"occurred_at"`
	}
	if id == "" || json.Unmarshal([]byte(data), &e) != nil || e.At.IsZero() {
		return
	}
	l.last = id
	// An event from before the watch began is history the stream replays, not a live one.
	if l.seen[id] || e.At.Before(l.since) {
		return
	}
	l.seen[id] = true
	d := float64(l.now().Sub(e.At).Microseconds()) / 1000
	if d < 0 {
		l.behind++ // this machine's clock is behind the engine's: the figure is not to be trusted
		d = 0
	}
	l.delays = append(l.delays, d)
}

func (l *liveReader) result(reconnects int, target time.Duration) Live {
	slices.Sort(l.delays)
	r := Live{
		Events: len(l.delays), Reconnects: reconnects, Resets: l.resets, ClockBehind: l.behind,
		TargetMS: int(target.Milliseconds()),
		P50:      nearestRank(l.delays, 50), P95: nearestRank(l.delays, 95), P99: nearestRank(l.delays, 99), Max: nearestRank(l.delays, 100),
	}
	r.WithinTarget = r.Events > 0 && r.ClockBehind == 0 && r.P95 < float64(r.TargetMS)
	return r
}

// nearestRank is the nearest-rank percentile of a sorted list: always a delay that was measured.
func nearestRank(sorted []float64, pct float64) float64 {
	if len(sorted) == 0 {
		return 0
	}
	return sorted[max(0, int(math.Ceil(pct/100*float64(len(sorted))))-1)]
}

func live(args []string) {
	fs := flag.NewFlagSet("live", flag.ExitOnError)
	dash := fs.String("dashboard", "", "the bank dashboard's URL")
	signin := fs.String("signin", "", "the sign-in simulator's URL: adds a test user and signs in (local stack)")
	cookieFile := fs.String("cookie-file", "", "file with a signed-in browser's Cookie header (staging, where a person signs in)")
	length := fs.Duration("for", 0, "how long to listen (0: until interrupted)")
	target := fs.Duration("target", 2*time.Second, "p95 the events must be under")
	out := fs.String("out", "", "write the result here as well")
	_ = fs.Parse(args)
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if *length > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, *length)
		defer cancel()
	}
	jar, _ := cookiejar.New(nil)
	client := &http.Client{Jar: jar}
	cookie := ""
	switch {
	case *cookieFile != "":
		raw, err := os.ReadFile(*cookieFile)
		if err != nil {
			fail(err)
		}
		cookie = strings.TrimSpace(string(raw))
	case *signin != "":
		if err := signInAsViewer(client, *dash, *signin); err != nil {
			fail(err)
		}
	default:
		fail(errors.New("live needs -signin or -cookie-file"))
	}
	r, reconnects, err := follow(ctx, client, *dash+"/api/events", cookie, time.Second)
	if err != nil {
		fail(err)
	}
	res := r.result(reconnects, *target)
	raw, _ := json.MarshalIndent(res, "", " ")
	fmt.Println(string(raw))
	if *out != "" {
		if err := os.WriteFile(*out, append(raw, '\n'), 0o644); err != nil {
			fail(err)
		}
	}
	if !res.WithinTarget {
		os.Exit(1)
	}
}

// follow listens until ctx ends, reconnecting with Last-Event-ID as the browser does. A refusal
// (not signed in, not permitted) ends it: waiting would not help.
func follow(ctx context.Context, client *http.Client, stream, cookie string, retry time.Duration) (*liveReader, int, error) {
	l := &liveReader{now: time.Now, since: time.Now(), seen: map[string]bool{}}
	for opened := 0; ; {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, stream, nil)
		if err != nil {
			return nil, 0, err
		}
		if cookie != "" {
			req.Header.Set("Cookie", cookie)
		}
		if l.last != "" {
			req.Header.Set("Last-Event-ID", l.last)
		}
		resp, err := client.Do(req)
		if err == nil {
			if resp.StatusCode >= 400 && resp.StatusCode < 500 {
				_ = resp.Body.Close()
				return nil, 0, fmt.Errorf("the live stream answered %d", resp.StatusCode)
			}
			if resp.StatusCode == http.StatusOK {
				opened++
				_ = l.read(resp.Body)
			}
			_ = resp.Body.Close()
		}
		select {
		case <-ctx.Done():
			if opened == 0 {
				return nil, 0, errors.New("the live stream never opened")
			}
			return l, opened - 1, nil
		case <-time.After(retry):
		}
	}
}

// signInAsViewer adds a viewer to the sign-in simulator and signs in as a browser does; the
// simulator takes the user from login_hint.
func signInAsViewer(client *http.Client, dash, signin string) error {
	user := `{"username":"vwr.live","sub":"u-vwr-live","name":"vwr.live","roles":["VWR"],"amr":["pwd","otp"]}`
	resp, err := client.Post(signin+"/admin/users", "application/json", strings.NewReader(user))
	if err != nil {
		return err
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		return fmt.Errorf("adding the viewer: %d", resp.StatusCode)
	}
	step := *client
	step.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	next := dash + "/auth/login"
	for i := 0; i < 3; i++ {
		resp, err := step.Get(next)
		if err != nil {
			return err
		}
		_ = resp.Body.Close()
		if resp.StatusCode == http.StatusOK {
			return nil
		}
		to, err := url.Parse(resp.Header.Get("Location"))
		if resp.StatusCode != http.StatusFound || err != nil {
			return fmt.Errorf("sign-in step %d: %d", i+1, resp.StatusCode)
		}
		if i == 0 {
			q := to.Query()
			q.Set("login_hint", "vwr.live")
			to.RawQuery = q.Encode()
		}
		next = to.String()
	}
	return errors.New("sign-in did not finish")
}
