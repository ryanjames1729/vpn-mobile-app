// Package notify pushes stored alerts to ntfy. An alert is a row in the
// database first and a push second (docs/ARCHITECTURE.md section 6): this
// package reads the rows that are still waiting, sends them oldest first,
// and marks each one delivered once ntfy has accepted it. If ntfy is down
// the rows wait and are tried again.
//
// Delivery is at-least-once. If the server stops between ntfy accepting a
// push and the row being marked, that alert is pushed a second time.
package notify

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

// batch is how many waiting alerts one pass sends.
const batch = 20

// late is how old an alert must be at delivery for the push to say so.
const late = 10 * time.Minute

// maxBody keeps a push under ntfy's message limit of 4096 bytes.
const maxBody = 3500

// ErrRejected means ntfy refused the message itself (too long, malformed).
// Sending the same message again cannot succeed.
var ErrRejected = errors.New("ntfy rejected the message")

// Message is one push.
type Message struct {
	Title    string
	Body     string
	Priority int
	Tag      string
}

// Sender delivers one push, or says why it could not.
type Sender interface {
	Send(ctx context.Context, m Message) error
}

// Queue is the part of the store this package needs.
type Queue interface {
	Undelivered(ctx context.Context, limit int) ([]store.StoredAlert, error)
	MarkDelivered(ctx context.Context, id int64, now time.Time) error
	MarkAttempt(ctx context.Context, id int64) error
}

// Ntfy publishes to one topic of an ntfy server, with a token that may only
// write to that topic.
type Ntfy struct {
	URL    string // for example http://127.0.0.1:2587
	Topic  string
	Token  string
	Client *http.Client
}

// Send publishes m. Anything but a 2xx answer is an error.
func (n *Ntfy) Send(ctx context.Context, m Message) error {
	body, err := json.Marshal(map[string]any{
		"topic":    n.Topic,
		"title":    m.Title,
		"message":  m.Body,
		"priority": m.Priority,
		"tags":     []string{m.Tag},
	})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, n.URL+"/", bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+n.Token)
	resp, err := n.Client.Do(req)
	if err != nil {
		// The error of a failed request holds the URL, never the token.
		return err
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, io.LimitReader(resp.Body, 64*1024))
	switch {
	case resp.StatusCode == http.StatusBadRequest || resp.StatusCode == http.StatusRequestEntityTooLarge:
		return fmt.Errorf("%w (status %d)", ErrRejected, resp.StatusCode)
	case resp.StatusCode < 200 || resp.StatusCode > 299:
		return fmt.Errorf("ntfy answered %d", resp.StatusCode)
	}
	return nil
}

// Run sends what is waiting at start, on every tick and whenever wake
// fires, until ctx is cancelled. now, tick and wake are injected so tests
// can drive them.
func Run(ctx context.Context, q Queue, s Sender, now func() time.Time, tick <-chan time.Time, wake <-chan struct{}, log *slog.Logger) {
	failing := false
	for {
		// Keep going while full batches go out, so a backlog drains at once.
		for {
			sent, waiting, err := Once(ctx, q, s, now())
			switch {
			case err != nil && !failing:
				// Said once when it starts failing, not on every retry.
				log.Warn("could not push an alert; it stays stored and is retried", "error", err.Error(), "waiting", waiting)
				failing = true
			case err == nil && failing:
				log.Info("pushing alerts works again")
				failing = false
			}
			if sent > 0 {
				log.Info("pushed alerts", "count", sent)
			}
			if err != nil || sent < batch || ctx.Err() != nil {
				break
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-tick:
		case <-wake:
		}
	}
}

// Once sends one batch of waiting alerts, oldest first, and stops at the
// first failure so that alerts arrive in the order they were raised. It
// returns how many were sent and how many of the batch are still waiting.
func Once(ctx context.Context, q Queue, s Sender, now time.Time) (sent, waiting int, err error) {
	pending, err := q.Undelivered(ctx, batch)
	if err != nil {
		return 0, 0, err
	}
	for i, a := range pending {
		err := s.Send(ctx, message(a, now))
		if errors.Is(err, ErrRejected) {
			// ntfy will never take this text. Left as it is, it would be
			// retried for ever and hold back every alert behind it. A plain
			// stand-in goes out in its place; the full text stays in the
			// history.
			err = s.Send(ctx, standIn(a))
		}
		if err != nil {
			if markErr := q.MarkAttempt(ctx, a.ID); markErr != nil {
				return sent, len(pending) - i, markErr
			}
			return sent, len(pending) - i, err
		}
		if err := q.MarkDelivered(ctx, a.ID, now); err != nil {
			return sent, len(pending) - i, err
		}
		sent++
	}
	return sent, 0, nil
}

// standIn is what is pushed when ntfy refuses an alert's own text.
func standIn(a store.StoredAlert) Message {
	return Message{
		Title:    "homeshield alert",
		Body:     "An alert raised at " + alerts.Stamp(a.CreatedAt) + " could not be sent as written. Read it on the server: scripts/admin.sh alerts",
		Priority: a.Priority,
		Tag:      a.Rule,
	}
}

func message(a store.StoredAlert, now time.Time) Message {
	body := a.Body
	if len(body) > maxBody {
		body = body[:maxBody] + "..."
	}
	if now.Sub(a.CreatedAt) >= late {
		body += "\n(Raised " + alerts.Stamp(a.CreatedAt) + "; delivered late.)"
	}
	return Message{Title: a.Title, Body: body, Priority: a.Priority, Tag: a.Rule}
}
