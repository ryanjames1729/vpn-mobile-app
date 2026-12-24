package notify

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

var (
	ctx  = context.Background()
	base = time.Unix(1798000000, 0).UTC()
)

// A made-up token in ntfy's format. Built here, not written out, so that the
// repository's secret scanner has nothing that looks like a credential.
var token = "tk_" + strings.Repeat("test", 7) + "t"

// fakeNtfy records what was published and can be switched off.
type fakeNtfy struct {
	mu       sync.Mutex
	down     bool
	status   int
	received []map[string]any
	requests int // every request, accepted or not
	auth     []string
	got      chan struct{}
}

func (f *fakeNtfy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.requests++
	if f.down {
		w.WriteHeader(http.StatusBadGateway)
		return
	}
	if f.status != 0 {
		w.WriteHeader(f.status)
		return
	}
	var m map[string]any
	if r.Method != http.MethodPost || r.URL.Path != "/" || json.NewDecoder(r.Body).Decode(&m) != nil {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	// A message this ntfy will never accept, however often it is sent.
	if title, _ := m["title"].(string); strings.Contains(title, "unsendable") {
		w.WriteHeader(http.StatusBadRequest)
		return
	}
	f.received = append(f.received, m)
	f.auth = append(f.auth, r.Header.Get("Authorization"))
	if f.got != nil {
		f.got <- struct{}{}
	}
	io.WriteString(w, `{"id":"x"}`)
}

func (f *fakeNtfy) set(down bool) {
	f.mu.Lock()
	f.down = down
	f.mu.Unlock()
}

func (f *fakeNtfy) titles() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []string
	for _, m := range f.received {
		out = append(out, m["title"].(string))
	}
	return out
}

func setup(t *testing.T) (*store.Store, *fakeNtfy, *Ntfy) {
	t.Helper()
	s, err := store.Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	fake := &fakeNtfy{}
	server := httptest.NewServer(fake)
	t.Cleanup(server.Close)
	return s, fake, &Ntfy{URL: server.URL, Topic: "hs-alerts", Token: token, Client: server.Client()}
}

func add(t *testing.T, s *store.Store, title string, at time.Time) {
	t.Helper()
	if err := s.AddAlert(ctx, alerts.Alert{Rule: alerts.RuleTest, Priority: alerts.PriorityHigh, Title: title, Body: "body of " + title}, at); err != nil {
		t.Fatal(err)
	}
}

func TestSendPublishesToTheTopicWithTheToken(t *testing.T) {
	_, fake, ntfy := setup(t)
	err := ntfy.Send(ctx, Message{Title: "pixel: screen_lock now fails", Body: "line one\nline two", Priority: 5, Tag: "posture_drop"})
	if err != nil {
		t.Fatal(err)
	}
	if len(fake.received) != 1 || fake.auth[0] != "Bearer "+token {
		t.Fatalf("received %v with auth %q", fake.received, fake.auth)
	}
	m := fake.received[0]
	if m["topic"] != "hs-alerts" || m["title"] != "pixel: screen_lock now fails" || m["message"] != "line one\nline two" ||
		m["priority"] != float64(5) || len(m["tags"].([]any)) != 1 || m["tags"].([]any)[0] != "posture_drop" {
		t.Errorf("published message: %v", m)
	}

	// Anything but success is an error, and the error never holds the token.
	for _, status := range []int{401, 403, 429, 500} {
		fake.status = status
		err := ntfy.Send(ctx, Message{Title: "t"})
		if err == nil {
			t.Errorf("ntfy answered %d and Send reported success", status)
		} else if strings.Contains(err.Error(), token) {
			t.Errorf("the error holds the token: %v", err)
		}
	}
	ntfy.URL = "http://127.0.0.1:1" // nothing listens here
	if err := ntfy.Send(ctx, Message{Title: "t"}); err == nil || strings.Contains(err.Error(), token) {
		t.Errorf("unreachable ntfy: %v", err)
	}
}

func TestAlertsWaitWhileNtfyIsDownAndArriveInOrder(t *testing.T) {
	s, fake, ntfy := setup(t)
	add(t, s, "first", base)
	add(t, s, "second", base.Add(time.Minute))
	add(t, s, "third", base.Add(2*time.Minute))

	fake.set(true)
	for i := 0; i < 3; i++ {
		sent, waiting, err := Once(ctx, s, ntfy, base.Add(3*time.Minute))
		if err == nil || sent != 0 || waiting != 3 {
			t.Fatalf("ntfy is down: sent %d, waiting %d, err %v", sent, waiting, err)
		}
	}
	list, _ := s.Alerts(ctx, 10)
	for _, a := range list {
		if a.DeliveredAt != nil {
			t.Fatalf("an alert was marked delivered while ntfy was down: %+v", a)
		}
	}
	// Only the oldest was tried: sending stops at the first failure, so
	// that alerts arrive in the order they were raised.
	if list[2].Attempts != 3 || list[1].Attempts != 0 || list[0].Attempts != 0 {
		t.Errorf("attempts, newest first: %d %d %d; want 0 0 3", list[0].Attempts, list[1].Attempts, list[2].Attempts)
	}

	fake.set(false)
	at := base.Add(5 * time.Minute)
	sent, waiting, err := Once(ctx, s, ntfy, at)
	if err != nil || sent != 3 || waiting != 0 {
		t.Fatalf("ntfy is back: sent %d, waiting %d, err %v", sent, waiting, err)
	}
	if got := strings.Join(fake.titles(), ","); got != "first,second,third" {
		t.Errorf("arrived as %q", got)
	}
	list, _ = s.Alerts(ctx, 10)
	for _, a := range list {
		if a.DeliveredAt == nil || !a.DeliveredAt.Equal(at) {
			t.Errorf("not marked delivered at the time of the push: %+v", a)
		}
	}
	// Nothing is sent twice.
	if sent, _, _ := Once(ctx, s, ntfy, at); sent != 0 || len(fake.titles()) != 3 {
		t.Errorf("a second pass sent %d more", sent)
	}
}

func TestALatePushSaysWhenItWasRaised(t *testing.T) {
	s, fake, ntfy := setup(t)
	add(t, s, "on time", base)
	Once(ctx, s, ntfy, base.Add(9*time.Minute))
	add(t, s, "late", base)
	Once(ctx, s, ntfy, base.Add(3*time.Hour))
	if body := fake.received[0]["message"].(string); body != "body of on time" {
		t.Errorf("a prompt push was changed: %q", body)
	}
	if body := fake.received[1]["message"].(string); !strings.Contains(body, "body of late") || !strings.Contains(body, "Raised 2026-12-23 04:26 UTC; delivered late") {
		t.Errorf("a late push must say when it was raised: %q", body)
	}
}

func TestALongBodyIsCut(t *testing.T) {
	s, fake, ntfy := setup(t)
	if err := s.AddAlert(ctx, alerts.Alert{Rule: alerts.RuleTest, Title: "long", Body: strings.Repeat("x", 10000)}, base); err != nil {
		t.Fatal(err)
	}
	if _, _, err := Once(ctx, s, ntfy, base); err != nil {
		t.Fatal(err)
	}
	if n := len(fake.received[0]["message"].(string)); n > 4000 {
		t.Errorf("pushed a body of %d bytes; ntfy's limit is 4096", n)
	}
}

type failingQueue struct{ Queue }

func (failingQueue) Undelivered(context.Context, int) ([]store.StoredAlert, error) {
	return nil, errors.New("database is locked")
}

func TestRunSendsAtStartOnTickAndOnWake(t *testing.T) {
	s, fake, ntfy := setup(t)
	fake.got = make(chan struct{}, 100)
	runCtx, cancel := context.WithCancel(ctx)
	tick := make(chan time.Time)
	wake := make(chan struct{}, 1)
	done := make(chan struct{})
	log := slog.New(slog.NewTextHandler(io.Discard, nil))

	add(t, s, "waiting at start", base)
	go func() {
		Run(runCtx, s, ntfy, func() time.Time { return base }, tick, wake, log)
		close(done)
	}()
	arrived := func(what string) {
		t.Helper()
		select {
		case <-fake.got:
		case <-time.After(5 * time.Second):
			t.Fatalf("%s: nothing was pushed", what)
		}
	}
	arrived("at start")

	add(t, s, "on wake", base)
	wake <- struct{}{}
	arrived("on wake")

	// ntfy goes down, an alert is raised, ntfy returns: the next tick sends it.
	fake.set(true)
	add(t, s, "after an outage", base)
	wake <- struct{}{}
	tick <- base
	fake.set(false)
	tick <- base
	arrived("on the tick after an outage")

	if got := strings.Join(fake.titles(), ","); got != "waiting at start,on wake,after an outage" {
		t.Errorf("arrived as %q", got)
	}
	cancel()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("Run did not stop when cancelled")
	}

	// A database error is survived too.
	runCtx, cancel = context.WithCancel(ctx)
	done = make(chan struct{})
	go func() {
		Run(runCtx, failingQueue{}, ntfy, func() time.Time { return base }, tick, wake, log)
		close(done)
	}()
	tick <- base
	tick <- base
	cancel()
	<-done
}

func TestABacklogDrainsInOnePass(t *testing.T) {
	s, fake, ntfy := setup(t)
	fake.got = make(chan struct{}, 100)
	for i := 0; i < 2*batch+5; i++ {
		add(t, s, "alert", base)
	}
	runCtx, cancel := context.WithCancel(ctx)
	defer cancel()
	go Run(runCtx, s, ntfy, func() time.Time { return base }, make(chan time.Time), make(chan struct{}), slog.New(slog.NewTextHandler(io.Discard, nil)))
	for i := 0; i < 2*batch+5; i++ {
		select {
		case <-fake.got:
		case <-time.After(5 * time.Second):
			t.Fatalf("only %d of %d were pushed without a tick", i, 2*batch+5)
		}
	}
}

func TestAMessageNtfyRefusesDoesNotBlockTheOnesBehindIt(t *testing.T) {
	s, fake, ntfy := setup(t)
	add(t, s, "before", base)
	add(t, s, "unsendable", base)
	add(t, s, "after", base)

	sent, waiting, err := Once(ctx, s, ntfy, base)
	if err != nil || sent != 3 || waiting != 0 {
		t.Fatalf("sent %d, waiting %d, err %v; want all three handled", sent, waiting, err)
	}
	if got := strings.Join(fake.titles(), ","); got != "before,homeshield alert,after" {
		t.Fatalf("arrived as %q; the refused alert must go out as a stand-in, in its place", got)
	}
	standIn := fake.received[1]
	if body := standIn["message"].(string); !strings.Contains(body, "2026-12-23 04:26 UTC") || !strings.Contains(body, "admin.sh alerts") || strings.Contains(body, "unsendable") {
		t.Errorf("stand-in body: %q", body)
	}
	if standIn["priority"] != float64(alerts.PriorityHigh) {
		t.Errorf("the stand-in must keep the alert's priority: %v", standIn["priority"])
	}
	// The history keeps the real text.
	list, _ := s.Alerts(ctx, 10)
	if list[1].Title != "unsendable" || list[1].DeliveredAt == nil {
		t.Errorf("history: %+v", list[1])
	}

	// A refusal of the credentials is different: nothing is given up on.
	add(t, s, "later", base)
	fake.status = http.StatusForbidden
	before := fake.requests
	if sent, waiting, err := Once(ctx, s, ntfy, base); err == nil || sent != 0 || waiting != 1 {
		t.Errorf("a 403 must leave the alert waiting: sent %d, waiting %d, err %v", sent, waiting, err)
	}
	if fake.requests != before+1 {
		t.Errorf("a 403 is about the token, not the message: no stand-in should be tried (%d requests)", fake.requests-before)
	}
}
