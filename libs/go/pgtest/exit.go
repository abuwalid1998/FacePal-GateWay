package pgtest

import "sync"

var (
	exitMu sync.Mutex
	atExit []func()
)

// stopAtExit registers cleanup that Main runs after the tests.
func stopAtExit(f func()) {
	exitMu.Lock()
	defer exitMu.Unlock()
	atExit = append(atExit, f)
}

// Stop stops the server. Call it from TestMain after m.Run, or the server outlives the tests.
func Stop() {
	exitMu.Lock()
	defer exitMu.Unlock()
	for _, f := range atExit {
		f()
	}
	atExit = nil
}
