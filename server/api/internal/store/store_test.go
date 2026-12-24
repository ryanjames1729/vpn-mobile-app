package store

import (
	"context"
	"errors"
	"path/filepath"
	"sync"
	"testing"
	"time"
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

	if err := s.RecordCheckin(ctx, "a-device", "nonce-1", expires, 86, `{"x":1}`, base); err != nil {
		t.Fatal(err)
	}
	if err := s.RecordCheckin(ctx, "a-device", "nonce-1", expires, 86, `{"x":1}`, base); !errors.Is(err, ErrReplay) {
		t.Fatalf("replay: got %v", err)
	}
	if n, _ := s.CheckinCount(ctx, "a-device"); n != 1 {
		t.Fatalf("a replay must store nothing; have %d check-ins", n)
	}
	// Nonces are per device: another device may happen to use the same one.
	if err := s.RecordCheckin(ctx, "b-device", "nonce-1", expires, 50, `{}`, base); err != nil {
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
	if err := s.RecordCheckin(ctx, "a-device", "n", base.Add(3*time.Hour), 1, `{}`, base.Add(2*time.Hour)); !errors.Is(err, ErrRevoked) {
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
		if err := s.RecordCheckin(ctx, "a-device", "n"+string(rune('0'+i)), at.Add(5*time.Minute), 80, `{}`, at); err != nil {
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
