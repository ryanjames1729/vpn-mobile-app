package retention

import (
	"context"
	"io"
	"log/slog"
	"testing"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

type fakePurger struct {
	calls chan time.Time
}

func (f *fakePurger) Purge(_ context.Context, now time.Time, retention time.Duration) (store.PurgeResult, error) {
	if retention != 90*24*time.Hour {
		panic("retention not passed through")
	}
	f.calls <- now
	return store.PurgeResult{}, nil
}

func TestRunPurgesAtStartAndOnEveryTick(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	clock := time.Unix(1798000000, 0)
	purger := &fakePurger{calls: make(chan time.Time)}
	tick := make(chan time.Time)
	done := make(chan struct{})
	go func() {
		Run(ctx, purger, 90*24*time.Hour, func() time.Time { return clock }, tick, slog.New(slog.NewTextHandler(io.Discard, nil)))
		close(done)
	}()

	expect := func(want time.Time) {
		t.Helper()
		select {
		case got := <-purger.calls:
			if !got.Equal(want) {
				t.Fatalf("purged with time %v, want %v", got, want)
			}
		case <-time.After(5 * time.Second):
			t.Fatal("no purge happened")
		}
	}
	expect(clock) // at start, before any tick

	for i := 0; i < 3; i++ {
		clock = clock.Add(time.Hour)
		tick <- clock
		expect(clock)
	}

	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not stop when cancelled")
	}
}
