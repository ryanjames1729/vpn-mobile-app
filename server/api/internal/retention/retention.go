// Package retention runs the purge job. See docs/ARCHITECTURE.md section 7.
package retention

import (
	"context"
	"log/slog"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

// Purger is the part of the store this package needs.
type Purger interface {
	Purge(ctx context.Context, now time.Time, retention time.Duration) (store.PurgeResult, error)
}

// Run purges once at start and then every interval, until ctx is cancelled.
// now and tick are injected so tests can drive time.
func Run(ctx context.Context, p Purger, retention time.Duration, now func() time.Time, tick <-chan time.Time, log *slog.Logger) {
	for {
		Once(ctx, p, retention, now(), log)
		select {
		case <-ctx.Done():
			return
		case <-tick:
		}
	}
}

// Once runs one purge and logs what it removed.
func Once(ctx context.Context, p Purger, retention time.Duration, now time.Time, log *slog.Logger) {
	result, err := p.Purge(ctx, now, retention)
	if err != nil {
		log.Error("purge failed", "error", err.Error())
		return
	}
	if result.Total() > 0 {
		log.Info("purged", "checkins", result.Checkins, "tokens", result.Tokens, "nonces", result.Nonces, "failures", result.Failures, "alerts", result.Alerts, "apps", result.Apps)
	}
}
