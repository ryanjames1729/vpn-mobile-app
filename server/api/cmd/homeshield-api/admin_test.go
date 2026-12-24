package main

import (
	"bytes"
	"context"
	"net"
	"net/url"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/tlscert"
)

func testConfig(t *testing.T) config {
	t.Helper()
	dir := t.TempDir()
	return config{listen: "10.8.0.1:8443", dataDir: dir, tlsDir: dir, interval: time.Hour, retention: 90 * 24 * time.Hour}
}

func run(t *testing.T, cfg config, args ...string) (string, error) {
	t.Helper()
	var out bytes.Buffer
	err := admin(cfg, args, &out)
	return out.String(), err
}

func TestEnrollLink(t *testing.T) {
	cfg := testConfig(t)
	if _, err := run(t, cfg, "enroll-link", "pixel"); err == nil || !strings.Contains(err.Error(), "start the server") {
		t.Fatalf("without a certificate the command must say to start the server; got %v", err)
	}
	if _, err := tlscert.Ensure(cfg.tlsDir, net.ParseIP("10.8.0.1"), time.Now()); err != nil {
		t.Fatal(err)
	}
	pin, _ := tlscert.PinOfFile(cfg.tlsDir)

	out, err := run(t, cfg, "enroll-link", "pixel-8")
	if err != nil {
		t.Fatal(err)
	}
	link, err := url.Parse(strings.TrimSpace(out))
	if err != nil || link.Scheme != "homeshield" || link.Host != "enroll" {
		t.Fatalf("not an enrollment link: %q", out)
	}
	q := link.Query()
	if q.Get("u") != "https://10.8.0.1:8443" || q.Get("p") != pin || q.Get("n") != "pixel-8" {
		t.Errorf("link fields: %v", q)
	}

	// The database holds the token's hash, usable once, and not the token.
	db, err := store.Open(context.Background(), cfg.dbPath())
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	hash, err := auth.HashToken(q.Get("t"))
	if err != nil {
		t.Fatal(err)
	}
	if name, err := db.TokenDeviceName(context.Background(), hash, time.Now()); err != nil || name != "pixel-8" {
		t.Errorf("token not usable: %q, %v", name, err)
	}
	if _, err := db.TokenDeviceName(context.Background(), hash, time.Now().Add(16*time.Minute)); err == nil {
		t.Error("the token must expire within 16 minutes")
	}

	for _, bad := range []string{"", "has space", "-leading", strings.Repeat("a", 33), "semi;colon"} {
		if _, err := run(t, cfg, "enroll-link", bad); err == nil {
			t.Errorf("device name %q should be refused", bad)
		}
	}
}

func TestDevicesRevokeAndPin(t *testing.T) {
	cfg := testConfig(t)
	tlscert.Ensure(cfg.tlsDir, net.ParseIP("10.8.0.1"), time.Now())
	ctx := context.Background()
	db, err := store.Open(ctx, cfg.dbPath())
	if err != nil {
		t.Fatal(err)
	}
	_, hash, _ := auth.NewToken()
	db.CreateToken(ctx, hash, "pixel", time.Now(), time.Minute)
	id, _ := auth.NewDeviceID()
	if _, err := db.Enroll(ctx, hash, id, []byte("k"), "[]", "10.8.0.2", time.Now()); err != nil {
		t.Fatal(err)
	}
	db.Close()

	out, err := run(t, cfg, "devices")
	if err != nil || !strings.Contains(out, id) || !strings.Contains(out, "active") || !strings.Contains(out, "10.8.0.2") {
		t.Fatalf("devices: %q, %v", out, err)
	}

	// A new link for a name that is already enrolled says so, on the side
	// channel, and still prints a clean link.
	var notes bytes.Buffer
	warnings = &notes
	defer func() { warnings = os.Stderr }()
	out, err = run(t, cfg, "enroll-link", "pixel")
	if err != nil || !strings.HasPrefix(out, "homeshield://enroll?") || strings.Count(out, "\n") != 1 {
		t.Fatalf("enroll-link output must be the link alone: %q, %v", out, err)
	}
	if !strings.Contains(notes.String(), id) {
		t.Errorf("no note about the device already enrolled under that name: %q", notes.String())
	}
	notes.Reset()
	if _, err := run(t, cfg, "enroll-link", "tablet"); err != nil || notes.Len() != 0 {
		t.Errorf("a new name must not raise a note: %q, %v", notes.String(), err)
	}
	if _, err := run(t, cfg, "revoke", "not-an-id"); err == nil {
		t.Error("revoke must refuse something that is not a device ID")
	}
	if _, err := run(t, cfg, "revoke", strings.Repeat("0", 32)); err == nil {
		t.Error("revoke must refuse an unknown device")
	}
	if _, err := run(t, cfg, "revoke", id); err != nil {
		t.Fatal(err)
	}
	if out, _ := run(t, cfg, "devices"); !strings.Contains(out, "revoked") {
		t.Errorf("after revoke: %q", out)
	}
	// Revoking is told to the owner, once.
	run(t, cfg, "revoke", id)
	out, err = run(t, cfg, "alerts")
	if err != nil || strings.Count(out, "Device revoked: pixel") != 1 || strings.Count(out, "Device enrolled: pixel") != 1 {
		t.Errorf("alerts after enrolling and revoking twice: %q, %v", out, err)
	}
	if !strings.Contains(out, "waiting (0 tries)") || !strings.Contains(out, "device_event") {
		t.Errorf("an alert nobody has pushed must show as waiting: %q", out)
	}
	if out, err := run(t, cfg, "test-alert"); err != nil || !strings.Contains(out, "test alert stored") {
		t.Errorf("test-alert: %q, %v", out, err)
	}
	if out, _ := run(t, cfg, "alerts"); !strings.Contains(out, "homeshield test alert") {
		t.Errorf("the test alert is not listed: %q", out)
	}
	out, err = run(t, cfg, "pin")
	if err != nil || !strings.Contains(out, "pin: ") || !strings.Contains(out, "fingerprint: ") {
		t.Errorf("pin: %q, %v", out, err)
	}
	// The whole-certificate hash, as the ntfy app and browsers show it.
	if !regexp.MustCompile(`certificate sha256: ([0-9A-F]{2}:){31}[0-9A-F]{2}\n`).MatchString(out) {
		t.Errorf("pin must print the certificate's SHA-256: %q", out)
	}
	for _, args := range [][]string{{"failures"}, {"purge"}} {
		if _, err := run(t, cfg, args...); err != nil {
			t.Errorf("%v: %v", args, err)
		}
	}
	if _, err := run(t, cfg, "nonsense"); err == nil {
		t.Error("an unknown command must fail")
	}
}
