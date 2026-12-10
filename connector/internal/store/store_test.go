package store

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func open(t *testing.T) *Store {
	dir := filepath.Join(t.TempDir(), "data")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = s.Close() })
	return s
}

func TestAJtiIsAcceptedOnceEvenUnderConcurrencyAndAcrossRestarts(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "data")
	_ = os.Mkdir(dir, 0o700)
	s, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.Background()
	exp := time.Now().Add(time.Minute)
	var wg sync.WaitGroup
	var mu sync.Mutex
	accepted := 0
	for range 20 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := s.Accept(ctx, "jti_once", exp); err == nil {
				mu.Lock()
				accepted++
				mu.Unlock()
			} else if !errors.Is(err, ErrReplay) {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	if accepted != 1 {
		t.Fatalf("accepted %d times", accepted)
	}
	_ = s.Close()
	s, _ = Open(dir)
	defer func() { _ = s.Close() }()
	if err := s.Accept(ctx, "jti_once", exp); !errors.Is(err, ErrReplay) {
		t.Fatalf("after a restart: %v", err)
	}
	fi, _ := os.Stat(filepath.Join(dir, "connector.db"))
	if fi.Mode().Perm() != 0o600 {
		t.Fatalf("database mode %v", fi.Mode().Perm())
	}
}

func TestADataDirectoryOthersCanReadIsRefused(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "open")
	_ = os.Mkdir(dir, 0o755)
	if _, err := Open(dir); err == nil {
		t.Fatal("a world-readable data directory was accepted")
	}
}

func TestExpiredJtisAndDeliveredResultsArePurged(t *testing.T) {
	s := open(t)
	ctx := context.Background()
	clock := time.Unix(1_800_000_000, 0)
	s.Now = func() time.Time { return clock }
	_ = s.Accept(ctx, "jti_old", clock.Add(time.Minute))
	_ = s.Accept(ctx, "jti_new", clock.Add(time.Hour))
	clock = clock.Add(20 * time.Minute)
	if err := s.Purge(ctx, 10*time.Minute); err != nil {
		t.Fatal(err)
	}
	if err := s.Accept(ctx, "jti_old", clock.Add(time.Minute)); err != nil {
		t.Fatalf("an old jti long expired is forgotten: %v", err)
	}
	if err := s.Accept(ctx, "jti_new", clock.Add(time.Hour)); !errors.Is(err, ErrReplay) {
		t.Fatalf("a live jti was purged: %v", err)
	}
}

func TestResultsWaitUntilDelivered(t *testing.T) {
	s := open(t)
	ctx := context.Background()
	clock := time.Unix(1_800_000_000, 0)
	s.Now = func() time.Time { return clock }
	_ = s.AddResult(ctx, "pay_1:CREDITED", `{"a":1}`)
	_ = s.AddResult(ctx, "pay_1:CREDITED", `{"a":2}`) // the bank repeats itself
	due, _ := s.DueResults(ctx, 10)
	if len(due) != 1 || due[0].Body != `{"a":1}` {
		t.Fatalf("due %+v", due)
	}
	_ = s.Retry(ctx, "pay_1:CREDITED", 503, 2*time.Second)
	if due, _ := s.DueResults(ctx, 10); len(due) != 0 {
		t.Fatal("due before its time")
	}
	clock = clock.Add(2 * time.Second)
	due, _ = s.DueResults(ctx, 10)
	if len(due) != 1 || due[0].Attempts != 1 {
		t.Fatalf("due %+v", due)
	}
	_ = s.Delivered(ctx, "pay_1:CREDITED", 204)
	if n, _ := s.Pending(ctx); n != 0 {
		t.Fatalf("pending %d", n)
	}
}
