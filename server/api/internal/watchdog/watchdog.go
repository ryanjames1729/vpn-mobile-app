// Package watchdog raises the missed-check-in alert: the one rule that
// fires because something did not happen. See docs/ARCHITECTURE.md section 6.
package watchdog

import (
	"context"
	"log/slog"
	"time"
)

// Raiser is the part of the store this package needs.
type Raiser interface {
	RaiseMissed(ctx context.Context, now time.Time, threshold, repeat time.Duration) (int, error)
}

// Config sets the rule's timing.
type Config struct {
	// Threshold is how long a device may be silent before it alerts.
	Threshold time.Duration
	// Repeat is how often the alert is raised again while the silence lasts.
	Repeat time.Duration
	// Grace is how long after start nothing is raised. While the server was
	// off, no phone could report: without this, every restart after a long
	// stop would blame the phone for the server's own silence. A phone that
	// is reachable checks in within the grace period and is never accused.
	Grace time.Duration
}

// Run checks for silent devices on every tick until ctx is cancelled, and
// calls raised after a check that raised something. now and tick are
// injected so tests can drive time.
func Run(ctx context.Context, r Raiser, cfg Config, now func() time.Time, tick <-chan time.Time, raised func(), log *slog.Logger) {
	started := now()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick:
		}
		at := now()
		if at.Sub(started) < cfg.Grace {
			continue
		}
		n, err := r.RaiseMissed(ctx, at, cfg.Threshold, cfg.Repeat)
		if err != nil {
			log.Error("could not check for missed check-ins", "error", err.Error())
			continue
		}
		if n > 0 {
			log.Info("raised missed-check-in alerts", "count", n)
			raised()
		}
	}
}
