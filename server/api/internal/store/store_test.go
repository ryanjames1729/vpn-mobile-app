package store

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
)

var (
	ctx  = context.Background()
	base = time.Unix(1798000000, 0).UTC()
)

func open(t *testing.T) *Store {
	t.Helper()
	s, err := Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s
}

func hash(b byte) []byte {
	h := make([]byte, 32)
	h[0] = b
	return h
}

func enrolled(t *testing.T, s *Store, id string) Device {
	t.Helper()
	h := hash(id[0])
	if err := s.CreateToken(ctx, h, "phone", base, 15*time.Minute); err != nil {
		t.Fatal(err)
	}
	d, err := s.Enroll(ctx, h, id, []byte("key"), "[]", "10.8.0.2", base)
	if err != nil {
		t.Fatal(err)
	}
	return d
}

func TestTokenIsUsableOnceAndOnlyUntilExpiry(t *testing.T) {
	s := open(t)
	if err := s.CreateToken(ctx, hash(1), "pixel", base, 15*time.Minute); err != nil {
		t.Fatal(err)
	}

	if _, err := s.TokenDeviceName(ctx, hash(9), base); !errors.Is(err, ErrTokenUnusable) {
		t.Errorf("unknown token: got %v", err)
	}
	if name, err := s.TokenDeviceName(ctx, hash(1), base.Add(14*time.Minute)); err != nil || name != "pixel" {
		t.Errorf("fresh token: name %q, err %v", name, err)
	}
	if _, err := s.Enroll(ctx, hash(1), "dev-late", []byte("k"), "[]", "10.8.0.2", base.Add(15*time.Minute)); !errors.Is(err, ErrTokenUnusable) || errors.Is(err, ErrTokenUsed) {
		t.Errorf("enroll at the moment of expiry: got %v", err)
	}
	if _, err := s.Device(ctx, "dev-late"); !errors.Is(err, ErrNotFound) {
		t.Error("a refused enrollment must not leave a device behind")
	}

	d, err := s.Enroll(ctx, hash(1), "dev-1", []byte("k"), "[]", "10.8.0.2", base.Add(time.Minute))
	if err != nil || d.Name != "pixel" {
		t.Fatalf("first use: device %+v, err %v", d, err)
	}
	stored, _ := s.Device(ctx, "dev-1")
	if stored.EnrolledFrom != "10.8.0.2" {
		t.Errorf("the address the enrollment came from was not stored: %+v", stored)
	}
	// A second use is refused, and told apart from "unknown" for the owner's
	// benefit: it is the sign of a leaked link.
	if _, err := s.Enroll(ctx, hash(1), "dev-2", []byte("k"), "[]", "10.8.0.3", base.Add(2*time.Minute)); !errors.Is(err, ErrTokenUsed) || !errors.Is(err, ErrTokenUnusable) {
		t.Errorf("second use of a token: got %v", err)
	}
	if _, err := s.TokenDeviceName(ctx, hash(1), base.Add(2*time.Minute)); !errors.Is(err, ErrTokenUsed) {
		t.Errorf("a used token must not look usable: got %v", err)
	}
	if _, err := s.TokenDeviceName(ctx, hash(9), base); errors.Is(err, ErrTokenUsed) {
		t.Error("an unknown token must not be reported as used")
	}
}

func TestConcurrentEnrollWithOneTokenHasOneWinner(t *testing.T) {
	s := open(t)
	if err := s.CreateToken(ctx, hash(1), "pixel", base, time.Hour); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	results := make([]error, 8)
	for i := range results {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, results[i] = s.Enroll(ctx, hash(1), "dev-"+string(rune('a'+i)), []byte("k"), "[]", "10.8.0.2", base)
		}()
	}
	wg.Wait()
	wins := 0
	for _, err := range results {
		switch {
		case err == nil:
			wins++
		case !errors.Is(err, ErrTokenUnusable):
			t.Errorf("unexpected error: %v", err)
		}
	}
	devices, _ := s.Devices(ctx)
	if wins != 1 || len(devices) != 1 {
		t.Fatalf("want exactly one enrollment, got %d wins and %d devices", wins, len(devices))
	}
}

func TestCheckinStoresOnceAndRefusesReplay(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	enrolled(t, s, "b-device")
	expires := base.Add(5 * time.Minute)

	if _, err := s.RecordCheckin(ctx, "a-device", "nonce-1", expires, alerts.Report{Score: 86}, `{"x":1}`, base); err != nil {
		t.Fatal(err)
	}
	if _, err := s.RecordCheckin(ctx, "a-device", "nonce-1", expires, alerts.Report{Score: 86}, `{"x":1}`, base); !errors.Is(err, ErrReplay) {
		t.Fatalf("replay: got %v", err)
	}
	if n, _ := s.CheckinCount(ctx, "a-device"); n != 1 {
		t.Fatalf("a replay must store nothing; have %d check-ins", n)
	}
	// Nonces are per device: another device may happen to use the same one.
	if _, err := s.RecordCheckin(ctx, "b-device", "nonce-1", expires, alerts.Report{Score: 50}, `{}`, base); err != nil {
		t.Fatalf("same nonce from another device: %v", err)
	}
	d, _ := s.Device(ctx, "a-device")
	if d.LastScore == nil || *d.LastScore != 86 || d.LastSeenAt == nil || !d.LastSeenAt.Equal(base) {
		t.Errorf("device not updated by its check-in: %+v", d)
	}
}

func TestRevokedDeviceCannotCheckIn(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	if err := s.Revoke(ctx, "a-device", base.Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	if err := s.Revoke(ctx, "a-device", base.Add(2*time.Hour)); err != nil {
		t.Fatal(err)
	}
	d, _ := s.Device(ctx, "a-device")
	if !d.Revoked() || !d.RevokedAt.Equal(base.Add(time.Hour)) {
		t.Errorf("revoking twice must keep the first time: %+v", d.RevokedAt)
	}
	if _, err := s.RecordCheckin(ctx, "a-device", "n", base.Add(3*time.Hour), alerts.Report{Score: 1}, `{}`, base.Add(2*time.Hour)); !errors.Is(err, ErrRevoked) {
		t.Fatalf("check-in from a revoked device: got %v", err)
	}
	if n, _ := s.CheckinCount(ctx, "a-device"); n != 0 {
		t.Error("a refused check-in must store nothing")
	}
	if err := s.Revoke(ctx, "no-such", base); !errors.Is(err, ErrNotFound) {
		t.Errorf("revoking an unknown device: got %v", err)
	}
}

func TestPurgeFollowsRetention(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	day := 24 * time.Hour
	retention := 90 * day

	// Check-ins at day 0, 30 and 89; nonces that expire five minutes later.
	for i, d := range []int{0, 30, 89} {
		at := base.Add(time.Duration(d) * day)
		if _, err := s.RecordCheckin(ctx, "a-device", "n"+string(rune('0'+i)), at.Add(5*time.Minute), alerts.Report{Score: 80}, `{}`, at); err != nil {
			t.Fatal(err)
		}
	}
	if err := s.CreateToken(ctx, hash(7), "spare", base, 15*time.Minute); err != nil {
		t.Fatal(err)
	}
	s.CountFailure(ctx, "bad_signature", "a-device", base)
	s.CountFailure(ctx, "bad_signature", "a-device", base)
	s.CountFailure(ctx, "unknown_device", "", base.Add(89*day))

	// One hour in: nothing has outlived its period except nonces, which are
	// kept only while their timestamp could still be accepted.
	r, err := s.Purge(ctx, base.Add(time.Hour), retention)
	if err != nil {
		t.Fatal(err)
	}
	if r.Checkins != 0 || r.Tokens != 0 || r.Failures != 0 || r.Nonces != 1 {
		t.Errorf("after one hour: %+v", r)
	}

	// Two days in: the used and the spare token are both a day past expiry.
	r, _ = s.Purge(ctx, base.Add(2*day), retention)
	if r.Tokens != 2 || r.Checkins != 0 {
		t.Errorf("after two days: %+v", r)
	}

	// Day 90 plus a minute: the first check-in and the first day's failure
	// counter are past retention. The rest are not.
	r, _ = s.Purge(ctx, base.Add(90*day+time.Minute), retention)
	if r.Checkins != 1 || r.Failures != 1 || r.Nonces != 2 {
		t.Errorf("after 90 days: %+v", r)
	}
	if n, _ := s.CheckinCount(ctx, "a-device"); n != 2 {
		t.Errorf("want 2 check-ins left, have %d", n)
	}

	// Far in the future everything dated goes, but the device stays.
	r, _ = s.Purge(ctx, base.Add(1000*day), retention)
	if r.Checkins != 2 || r.Failures != 1 || r.Nonces != 0 {
		t.Errorf("after 1000 days: %+v", r)
	}
	if list, _ := s.Alerts(ctx, 10); len(list) != 0 {
		t.Errorf("alerts past retention must go: %+v", list)
	}
	if devices, _ := s.Devices(ctx); len(devices) != 1 {
		t.Error("devices are never purged")
	}
}

func TestFailureCountersAddUp(t *testing.T) {
	s := open(t)
	for i := 0; i < 3; i++ {
		if err := s.CountFailure(ctx, "bad_signature", "", base.Add(time.Duration(i)*time.Minute)); err != nil {
			t.Fatal(err)
		}
	}
	failures, err := s.Failures(ctx)
	if err != nil || len(failures) != 1 || failures[0].Count != 3 || !failures[0].LastAt.Equal(base.Add(2*time.Minute)) {
		t.Fatalf("failures = %+v, err %v", failures, err)
	}
}

func TestReopenKeepsDataAndChecksSchemaVersion(t *testing.T) {
	path := filepath.Join(t.TempDir(), "test.db")
	s, err := Open(ctx, path)
	if err != nil {
		t.Fatal(err)
	}
	enrolled(t, s, "a-device")
	s.Close()

	s, err = Open(ctx, path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.Device(ctx, "a-device"); err != nil {
		t.Fatalf("device lost across a restart: %v", err)
	}
	if _, err := s.db.Exec(`UPDATE meta SET value = '999' WHERE key = 'schema_version'`); err != nil {
		t.Fatal(err)
	}
	s.Close()
	if _, err := Open(ctx, path); err == nil {
		t.Fatal("opening a database from a newer schema must fail, not carry on")
	}
}

// --- alerts ---

func items(pairs ...string) []alerts.Item {
	var out []alerts.Item
	for i := 0; i+2 < len(pairs); i += 3 {
		out = append(out, alerts.Item{ID: pairs[i], State: pairs[i+1], Severity: pairs[i+2]})
	}
	return out
}

// checkin records a report at the given time and returns how many alerts it raised.
func checkin(t *testing.T, s *Store, id string, at time.Time, r alerts.Report) int {
	t.Helper()
	n, err := s.RecordCheckin(ctx, id, "nonce-"+at.String(), at.Add(time.Hour), r, `{}`, at)
	if err != nil {
		t.Fatal(err)
	}
	return n
}

// summary lists the stored alerts, oldest first, as "rule/key/state".
func summary(t *testing.T, s *Store) []string {
	t.Helper()
	list, err := s.Alerts(ctx, 100)
	if err != nil {
		t.Fatal(err)
	}
	var out []string
	for i := len(list) - 1; i >= 0; i-- {
		a := list[i]
		state := "open"
		if a.ResolvedAt != nil {
			state = "closed"
		}
		out = append(out, a.Rule+"/"+a.Key+"/"+state)
	}
	return out
}

func same(a, b []string) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func TestEnrollAndRevokeEachRaiseOneAlert(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	list, _ := s.Alerts(ctx, 10)
	if len(list) != 1 || list[0].Rule != alerts.RuleDeviceEvent || list[0].DeviceID != "a-device" || list[0].DeliveredAt != nil {
		t.Fatalf("enrollment must store one waiting alert: %+v", list)
	}
	// The defence against a leaked enrollment link: name and source address.
	if !strings.Contains(list[0].Title, "phone") || !strings.Contains(list[0].Body, "10.8.0.2") || !strings.Contains(list[0].Body, "a-device") {
		t.Errorf("the enrollment alert must say the name, the address and the ID: %+v", list[0])
	}

	// An item fails, so one alert is open when the device is revoked.
	checkin(t, s, "a-device", base.Add(time.Hour), alerts.Report{Score: 100, Items: items("screen_lock", "pass", "critical")})
	checkin(t, s, "a-device", base.Add(2*time.Hour), alerts.Report{Score: 60, Items: items("screen_lock", "fail", "critical")})

	if err := s.Revoke(ctx, "a-device", base.Add(3*time.Hour)); err != nil {
		t.Fatal(err)
	}
	if err := s.Revoke(ctx, "a-device", base.Add(4*time.Hour)); err != nil {
		t.Fatal(err)
	}
	want := []string{"device_event/enrolled:a-device/closed", "posture_drop/screen_lock/closed", "device_event/revoked:a-device/closed"}
	if got := summary(t, s); !same(got, want) {
		t.Errorf("after revoking twice:\n got %v\nwant %v", got, want)
	}
	// A revoked device is not watched for silence.
	if n, _ := s.RaiseMissed(ctx, base.Add(1000*time.Hour), 12*time.Hour, 24*time.Hour); n != 0 {
		t.Errorf("a revoked device raised %d missed-check-in alerts", n)
	}
}

func TestPostureAlertsFireOncePerTransition(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	at := func(h int) time.Time { return base.Add(time.Duration(h) * time.Hour) }
	lock := func(state string) alerts.Report {
		score := 100
		if state != "pass" {
			score = 60
		}
		return alerts.Report{Score: score, Items: items("screen_lock", state, "critical", "usb_debugging", "fail", "high")}
	}

	// First report: the baseline. usb_debugging already fails; nothing fires.
	if n := checkin(t, s, "a-device", at(1), lock("pass")); n != 0 {
		t.Fatalf("the first report raised %d alerts; it must only set the baseline", n)
	}
	if n := checkin(t, s, "a-device", at(2), lock("pass")); n != 0 {
		t.Fatalf("an unchanged report raised %d alerts", n)
	}
	if n := checkin(t, s, "a-device", at(3), lock("fail")); n != 1 {
		t.Fatalf("pass to fail raised %d alerts, want 1", n)
	}
	// Still failing, report after report: no more alerts.
	for h := 4; h <= 6; h++ {
		if n := checkin(t, s, "a-device", at(h), lock("fail")); n != 0 {
			t.Fatalf("a check that stays failed raised %d more alerts at hour %d", n, h)
		}
	}
	// It can no longer be read, then fails again: still the same open alert.
	checkin(t, s, "a-device", at(7), lock("unknown"))
	if n := checkin(t, s, "a-device", at(8), lock("fail")); n != 0 {
		t.Fatalf("fail, unknown, fail raised %d alerts while the first is still open", n)
	}
	if n := checkin(t, s, "a-device", at(9), lock("pass")); n != 1 {
		t.Fatalf("recovery raised %d alerts, want 1 note", n)
	}
	if n := checkin(t, s, "a-device", at(10), lock("pass")); n != 0 {
		t.Fatalf("a recovered check raised %d more alerts", n)
	}
	// And a second, separate failure alerts again.
	if n := checkin(t, s, "a-device", at(11), lock("fail")); n != 1 {
		t.Fatalf("a second failure raised %d alerts, want 1", n)
	}

	want := []string{
		"device_event/enrolled:a-device/closed",
		"posture_drop/screen_lock/closed", // raised at hour 3, ended at hour 9
		"posture_drop/screen_lock/closed", // the "recovered" note
		"posture_drop/screen_lock/open",   // hour 11
	}
	if got := summary(t, s); !same(got, want) {
		t.Errorf("alert history:\n got %v\nwant %v", got, want)
	}
	list, _ := s.Alerts(ctx, 100)
	first := list[len(list)-2]
	if first.Priority != alerts.PriorityUrgent || first.ResolvedAt == nil || !first.ResolvedAt.Equal(at(9)) {
		t.Errorf("the first drop must be urgent and end at hour 9: %+v", first)
	}

	// "since" moves only when the state changes.
	var since int64
	if err := s.db.QueryRow(`SELECT since FROM item_state WHERE device_id = 'a-device' AND item_id = 'usb_debugging'`).Scan(&since); err != nil || since != at(1).Unix() {
		t.Errorf("usb_debugging has failed since hour 1; stored since=%d err=%v", since, err)
	}
	if err := s.db.QueryRow(`SELECT since FROM item_state WHERE device_id = 'a-device' AND item_id = 'screen_lock'`).Scan(&since); err != nil || since != at(11).Unix() {
		t.Errorf("screen_lock has failed since hour 11; stored since=%d err=%v", since, err)
	}
}

func TestARefusedCheckinRaisesNothing(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	good := alerts.Report{Score: 100, Items: items("screen_lock", "pass", "critical")}
	bad := alerts.Report{Score: 10, Items: items("screen_lock", "fail", "critical")}
	if _, err := s.RecordCheckin(ctx, "a-device", "n1", base.Add(time.Hour), good, `{}`, base); err != nil {
		t.Fatal(err)
	}
	// The same nonce again, now with a report that would alert.
	if n, err := s.RecordCheckin(ctx, "a-device", "n1", base.Add(time.Hour), bad, `{}`, base.Add(time.Minute)); !errors.Is(err, ErrReplay) || n != 0 {
		t.Fatalf("replay: n=%d err=%v", n, err)
	}
	if got := summary(t, s); len(got) != 1 {
		t.Errorf("a replayed report must leave no alert behind: %v", got)
	}
	d, _ := s.Device(ctx, "a-device")
	if *d.LastScore != 100 {
		t.Errorf("a replayed report changed the stored score to %d", *d.LastScore)
	}
}

func TestRiskyAppsAlertOncePerPackageAndAccess(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	at := func(h int) time.Time { return base.Add(time.Duration(h) * time.Hour) }
	app := func(pkg string, access ...string) alerts.App {
		return alerts.App{Package: pkg, Access: access, Source: "sideload"}
	}
	with := func(apps ...alerts.App) alerts.Report { return alerts.Report{Score: 90, Apps: apps} }

	if n := checkin(t, s, "a-device", at(1), with(app("com.old", "overlay"))); n != 0 {
		t.Fatalf("the first report raised %d alerts", n)
	}
	if n := checkin(t, s, "a-device", at(2), with(app("com.old", "overlay"), app("com.new", "accessibility"))); n != 1 {
		t.Fatalf("a new app raised %d alerts, want 1", n)
	}
	if n := checkin(t, s, "a-device", at(3), with(app("com.old", "overlay"), app("com.new", "accessibility"))); n != 0 {
		t.Fatalf("the same apps raised %d more alerts", n)
	}
	if n := checkin(t, s, "a-device", at(4), with(app("com.old", "overlay"), app("com.new", "accessibility", "overlay"))); n != 1 {
		t.Fatalf("an app gaining access raised %d alerts, want 1", n)
	}
	// Loses the access and gets it back: already seen, no alert. Nor when
	// the app drops out of the list and returns.
	checkin(t, s, "a-device", at(5), with(app("com.new", "accessibility")))
	if n := checkin(t, s, "a-device", at(6), with(app("com.old", "overlay"), app("com.new", "accessibility", "overlay"))); n != 0 {
		t.Fatalf("access seen before raised %d alerts", n)
	}

	list, _ := s.Alerts(ctx, 10)
	if list[0].Rule != alerts.RuleRiskyApp || !strings.Contains(list[0].Body, "com.new gained: overlay") {
		t.Errorf("newest alert: %+v", list[0])
	}
	if list[1].Rule != alerts.RuleRiskyApp || list[1].Key != "com.new" || !strings.Contains(list[1].Body, "com.new (new, from sideload) has: accessibility") {
		t.Errorf("first app alert: %+v", list[1])
	}

	// Not listed for longer than the retention period: forgotten, so its
	// return is news again.
	day := 24 * time.Hour
	r, err := s.Purge(ctx, at(6).Add(91*day), 90*day)
	if err != nil || r.Apps != 2 {
		t.Fatalf("purge: %+v, %v", r, err)
	}
	if n := checkin(t, s, "a-device", at(6).Add(92*day), with(app("com.old", "overlay"))); n != 1 {
		t.Errorf("an app forgotten after the retention period raised %d alerts on return, want 1", n)
	}
}

func TestMissedCheckinIsRaisedOnceThenDailyAndEndsOnReturn(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	threshold, repeat := 12*time.Hour, 24*time.Hour
	at := func(h float64) time.Time { return base.Add(time.Duration(h * float64(time.Hour))) }
	raise := func(h float64) int {
		t.Helper()
		n, err := s.RaiseMissed(ctx, at(h), threshold, repeat)
		if err != nil {
			t.Fatal(err)
		}
		return n
	}
	healthy := alerts.Report{Score: 100}

	checkin(t, s, "a-device", at(1), healthy)
	if n := raise(13); n != 0 {
		t.Fatalf("exactly at the threshold: raised %d", n)
	}
	if n := raise(13.01); n != 1 {
		t.Fatalf("just past the threshold: raised %d, want 1", n)
	}
	for _, h := range []float64{13.5, 20, 37} {
		if n := raise(h); n != 0 {
			t.Fatalf("hour %v: raised %d again within 24 hours of the last one", h, n)
		}
	}
	if n := raise(37.02); n != 1 {
		t.Fatalf("24 hours after the first alert: raised %d, want 1", n)
	}
	if n := raise(50); n != 0 {
		t.Fatalf("hour 50: raised %d", n)
	}

	// The phone returns: both alerts end, and a note says so.
	if n := checkin(t, s, "a-device", at(51), healthy); n != 1 {
		t.Fatalf("the returning check-in raised %d alerts, want the back-online note", n)
	}
	want := []string{
		"device_event/enrolled:a-device/closed",
		"missed_checkin//closed",
		"missed_checkin//closed",
		"missed_checkin//closed", // the note
	}
	if got := summary(t, s); !same(got, want) {
		t.Errorf("alert history:\n got %v\nwant %v", got, want)
	}
	list, _ := s.Alerts(ctx, 1)
	if list[0].Priority != alerts.PriorityLow || !strings.Contains(list[0].Title, "back online") || !strings.Contains(list[0].Body, "2 days") {
		t.Errorf("back-online note: %+v", list[0])
	}

	// Quiet again later: the cycle starts over.
	if n := raise(62); n != 0 {
		t.Fatalf("11 hours after the return: raised %d", n)
	}
	if n := raise(64); n != 1 {
		t.Fatalf("13 hours after the return: raised %d, want 1", n)
	}
}

func TestADeviceThatNeverReportsIsMissedFromItsEnrollment(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	if n, _ := s.RaiseMissed(ctx, base.Add(11*time.Hour), 12*time.Hour, 24*time.Hour); n != 0 {
		t.Fatalf("raised %d before the threshold", n)
	}
	if n, _ := s.RaiseMissed(ctx, base.Add(13*time.Hour), 12*time.Hour, 24*time.Hour); n != 1 {
		t.Fatalf("raised %d, want 1", n)
	}
	list, _ := s.Alerts(ctx, 1)
	if !strings.Contains(list[0].Body, "has not reported since") {
		t.Errorf("body: %q", list[0].Body)
	}
	// Its first report ends the alert but is still only a baseline.
	n := checkin(t, s, "a-device", base.Add(14*time.Hour), alerts.Report{Score: 40, Items: items("screen_lock", "fail", "critical")})
	if n != 1 {
		t.Fatalf("first report after silence raised %d alerts, want only the back-online note", n)
	}
}

func TestDeliveryQueue(t *testing.T) {
	s := open(t)
	for i := 0; i < 3; i++ {
		if err := s.AddAlert(ctx, alerts.Test(base), base.Add(time.Duration(i)*time.Minute)); err != nil {
			t.Fatal(err)
		}
	}
	waiting, err := s.Undelivered(ctx, 2)
	if err != nil || len(waiting) != 2 || waiting[0].ID > waiting[1].ID {
		t.Fatalf("want the two oldest, oldest first: %+v, %v", waiting, err)
	}
	if err := s.MarkAttempt(ctx, waiting[0].ID); err != nil {
		t.Fatal(err)
	}
	if err := s.MarkDelivered(ctx, waiting[0].ID, base.Add(time.Hour)); err != nil {
		t.Fatal(err)
	}
	// Marking again must not move the time.
	s.MarkDelivered(ctx, waiting[0].ID, base.Add(9*time.Hour))
	left, _ := s.Undelivered(ctx, 10)
	if len(left) != 2 || left[0].ID != waiting[1].ID {
		t.Fatalf("after one delivery: %+v", left)
	}
	all, _ := s.Alerts(ctx, 10)
	oldest := all[len(all)-1]
	if oldest.DeliveredAt == nil || !oldest.DeliveredAt.Equal(base.Add(time.Hour)) || oldest.Attempts != 2 || oldest.DeviceID != "" {
		t.Errorf("delivered alert: %+v", oldest)
	}
}

func TestUpgradeFromSchemaVersion1(t *testing.T) {
	path := filepath.Join(t.TempDir(), "old.db")
	// A database as milestone 7 left it: version 1, one device that has
	// reported, one check-in.
	old, err := sql.Open("sqlite", "file:"+path)
	if err != nil {
		t.Fatal(err)
	}
	for _, stmt := range []string{
		metaTable,
		schemaV1,
		`INSERT INTO meta(key, value) VALUES ('schema_version', '1')`,
		`INSERT INTO devices(id, name, public_key, attestation, enrolled_at, enrolled_from, last_seen_at, last_score)
		 VALUES ('a-device', 'pixel', x'00', '[]', 1798000000, '10.8.0.2', 1798003600, 95)`,
		`INSERT INTO checkins(device_id, received_at, score, payload) VALUES ('a-device', 1798003600, 95, '{}')`,
	} {
		if _, err := old.Exec(stmt); err != nil {
			t.Fatal(err)
		}
	}
	old.Close()

	s, err := Open(ctx, path)
	if err != nil {
		t.Fatalf("opening a version 1 database: %v", err)
	}
	defer s.Close()
	var version string
	if err := s.db.QueryRow(`SELECT value FROM meta WHERE key = 'schema_version'`).Scan(&version); err != nil || version != "2" {
		t.Fatalf("schema version after upgrade: %q, %v", version, err)
	}
	d, err := s.Device(ctx, "a-device")
	if err != nil || d.Name != "pixel" || *d.LastScore != 95 {
		t.Fatalf("device lost in the upgrade: %+v, %v", d, err)
	}
	if n, _ := s.CheckinCount(ctx, "a-device"); n != 1 {
		t.Errorf("check-ins lost in the upgrade: %d", n)
	}
	// The device reported under version 1, so its items are not known yet:
	// the next report sets their baseline. The score is known and compared.
	at := base.Add(2 * time.Hour)
	if n := checkin(t, s, "a-device", at, alerts.Report{Score: 90, Items: items("screen_lock", "fail", "critical")}); n != 0 {
		t.Errorf("first report after the upgrade raised %d alerts; items had no baseline yet", n)
	}
	if n := checkin(t, s, "a-device", at.Add(time.Hour), alerts.Report{Score: 70, Items: items("screen_lock", "fail", "critical")}); n != 1 {
		t.Errorf("a 20-point fall after the upgrade raised %d alerts, want 1", n)
	}

	// Opening it again changes nothing.
	s.Close()
	again, err := Open(ctx, path)
	if err != nil {
		t.Fatalf("reopening after the upgrade: %v", err)
	}
	again.Close()
}

func TestRecoveryClosesOnlyItsOwnAlert(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	at := func(h int) time.Time { return base.Add(time.Duration(h) * time.Hour) }
	both := func(lock, usb string) alerts.Report {
		return alerts.Report{Score: 50, Items: items("screen_lock", lock, "critical", "usb_debugging", usb, "high")}
	}
	checkin(t, s, "a-device", at(1), both("pass", "pass"))
	if n := checkin(t, s, "a-device", at(2), both("fail", "fail")); n != 2 {
		t.Fatalf("two checks failing raised %d alerts, want 2", n)
	}
	if n := checkin(t, s, "a-device", at(3), both("fail", "pass")); n != 1 {
		t.Fatalf("one check recovering raised %d alerts, want 1 note", n)
	}
	want := []string{
		"device_event/enrolled:a-device/closed",
		"posture_drop/screen_lock/open", // still failing: must stay open
		"posture_drop/usb_debugging/closed",
		"posture_drop/usb_debugging/closed", // the note
	}
	if got := summary(t, s); !same(got, want) {
		t.Errorf("alert history:\n got %v\nwant %v", got, want)
	}
	// So the check that still fails does not alert a second time.
	if n := checkin(t, s, "a-device", at(4), both("fail", "pass")); n != 0 {
		t.Errorf("the check that still fails raised %d more alerts", n)
	}
}

// An alert that is still open says what is wrong now. If the purge removed
// it, the server would forget the problem: no "back to normal" note when it
// is fixed, and nothing in the list while it lasts.
func TestPurgeKeepsTheNewestOpenAlert(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	day := 24 * time.Hour
	retention := 90 * day
	good := alerts.Report{Score: 100, Items: items("screen_lock", "pass", "critical")}
	bad := alerts.Report{Score: 60, Items: items("screen_lock", "fail", "critical")}

	checkin(t, s, "a-device", base.Add(time.Hour), good)
	if n := checkin(t, s, "a-device", base.Add(2*time.Hour), bad); n != 1 {
		t.Fatalf("want 1 alert for the lock screen, got %d", n)
	}

	// 200 days later the lock screen is still off and the alert is long past
	// retention. The enrollment alert, which is closed, goes. The open one stays.
	later := base.Add(200 * day)
	r, err := s.Purge(ctx, later, retention)
	if err != nil {
		t.Fatal(err)
	}
	if r.Alerts != 1 {
		t.Errorf("want only the closed enrollment alert purged, got %d", r.Alerts)
	}
	if got := summary(t, s); len(got) != 1 || got[0] != "posture_drop/screen_lock/open" {
		t.Fatalf("after the purge: %v", got)
	}

	// The fix is still noticed and announced.
	if n := checkin(t, s, "a-device", later.Add(time.Hour), good); n != 1 {
		t.Fatalf("want the \"back to normal\" note, got %d alerts", n)
	}

	// Once closed, the old alert is ordinary history and goes with the next purge.
	r, _ = s.Purge(ctx, later.Add(2*time.Hour), retention)
	if r.Alerts != 1 {
		t.Errorf("want the closed old alert purged, got %d", r.Alerts)
	}
	if got := summary(t, s); len(got) != 1 || got[0] != "posture_drop/screen_lock/closed" {
		t.Errorf("at the end: %v", got)
	}
}

// Of several open alerts of one kind, only the newest outlives retention, so
// a phone that stays silent for years does not fill the table.
func TestPurgeKeepsOnlyOneOpenAlertOfAKind(t *testing.T) {
	s := open(t)
	enrolled(t, s, "a-device")
	day := 24 * time.Hour
	for i := 1; i <= 3; i++ {
		a := alerts.Alert{Rule: alerts.RuleMissedCheckin, Key: "a-device", Priority: 4, Title: "silent", Body: "silent", Open: true}
		if err := s.AddAlert(ctx, a, base.Add(time.Duration(i)*day)); err != nil {
			t.Fatal(err)
		}
	}
	r, _ := s.Purge(ctx, base.Add(400*day), 90*day)
	if r.Alerts != 3 { // the enrollment alert and the two older silences
		t.Errorf("want 3 alerts purged, got %d", r.Alerts)
	}
	list, _ := s.Alerts(ctx, 10)
	if len(list) != 1 || !list[0].CreatedAt.Equal(base.Add(3*day)) {
		t.Errorf("want only the newest open alert left: %+v", list)
	}
}
