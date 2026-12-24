package watchdog

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"
)

type call struct {
	now               time.Time
	threshold, repeat time.Duration
}

type fakeRaiser struct {
	calls  chan call
	answer chan result
}

type result struct {
	n   int
	err error
}

func (f *fakeRaiser) RaiseMissed(_ context.Context, now time.Time, threshold, repeat time.Duration) (int, error) {
	f.calls <- call{now, threshold, repeat}
	r := <-f.answer
	return r.n, r.err
}

func TestWatchdog(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	start := time.Unix(1798000000, 0)
	var mu sync.Mutex // guards clock: the test sets it, the watchdog reads it
	clock := start
	raiser := &fakeRaiser{calls: make(chan call), answer: make(chan result)}
	tick := make(chan time.Time)
	raised := make(chan struct{}, 10)
	done := make(chan struct{})
	cfg := Config{Threshold: 12 * time.Hour, Repeat: 24 * time.Hour, Grace: 2 * time.Hour}
	// The watchdog notes its start time first. The test waits for that
	// before it moves the clock.
	running := make(chan struct{})
	var once sync.Once
	now := func() time.Time {
		mu.Lock()
		at := clock
		mu.Unlock()
		once.Do(func() { close(running) })
		return at
	}
	go func() {
		Run(ctx, raiser, cfg, now, tick, func() { raised <- struct{}{} }, slog.New(slog.NewTextHandler(io.Discard, nil)))
		close(done)
	}()
	<-running

	// step moves the clock, ticks, and reports whether the store was asked.
	step := func(at time.Duration, answer result) bool {
		t.Helper()
		mu.Lock()
		clock = start.Add(at)
		mu.Unlock()
		select {
		case tick <- start.Add(at):
		case <-time.After(5 * time.Second):
			t.Fatal("the watchdog is not listening for ticks")
		}
		select {
		case c := <-raiser.calls:
			if !c.now.Equal(start.Add(at)) || c.threshold != cfg.Threshold || c.repeat != cfg.Repeat {
				t.Fatalf("asked with %+v at clock %v", c, start.Add(at))
			}
			raiser.answer <- answer
			return true
		case <-time.After(200 * time.Millisecond):
			return false
		}
	}
	woke := func() bool {
		select {
		case <-raised:
			return true
		case <-time.After(200 * time.Millisecond):
			return false
		}
	}

	// During the grace period nothing is checked: the server has just
	// started and no phone has had the chance to report.
	for _, at := range []time.Duration{time.Minute, time.Hour, 2*time.Hour - time.Second} {
		if step(at, result{}) {
			t.Fatalf("checked for silence %v after start, inside the grace period", at)
		}
	}
	if !step(2*time.Hour, result{n: 0}) {
		t.Fatal("did not check once the grace period was over")
	}
	if woke() {
		t.Fatal("signalled new alerts when none were raised")
	}
	if !step(3*time.Hour, result{n: 2}) || !woke() {
		t.Fatal("alerts were raised but delivery was not woken")
	}
	// A failing database is logged and tried again at the next tick.
	if !step(4*time.Hour, result{err: errors.New("database is locked")}) {
		t.Fatal("no check at hour 4")
	}
	if woke() {
		t.Fatal("signalled new alerts after an error")
	}
	if !step(5*time.Hour, result{n: 1}) || !woke() {
		t.Fatal("the watchdog did not carry on after an error")
	}

	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not stop when cancelled")
	}
}
