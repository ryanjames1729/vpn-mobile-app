package httpapi

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

var ctx = context.Background()

// world is a server with a clock the test controls.
type world struct {
	t       *testing.T
	store   *store.Store
	handler http.Handler
	now     time.Time
	logs    *bytes.Buffer
	wakes   int // how often the handler said "new alerts are stored"
}

func newWorld(t *testing.T) *world {
	t.Helper()
	s, err := store.Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	w := &world{t: t, store: s, now: time.Unix(1798000000, 0), logs: &bytes.Buffer{}}
	w.limits(NewRateLimiter(1000, 1000), NewRateLimiter(1000, 1000))
	return w
}

// limits rebuilds the handler with the given rate limiters.
func (w *world) limits(failures, perDevice *RateLimiter) {
	w.handler = New(Config{
		Store:          w.store,
		Now:            func() time.Time { return w.now },
		Interval:       time.Hour,
		FailureLimiter: failures,
		DeviceLimiter:  perDevice,
		AlertsRaised:   func() { w.wakes++ },
		Log:            slog.New(slog.NewJSONHandler(w.logs, nil)),
	})
}

func newKey(t *testing.T) *ecdsa.PrivateKey {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

// request describes one signed request; tests override fields to break it.
type request struct {
	path      string
	deviceID  string
	key       *ecdsa.PrivateKey
	body      []byte
	timestamp int64
	nonce     string
	// signedBody and signedPath, when set, are what gets signed instead of
	// what gets sent.
	signedBody []byte
	signedPath string
	mutate     func(*http.Request)
}

func (w *world) send(q request) (int, map[string]any) {
	w.t.Helper()
	if q.timestamp == 0 {
		q.timestamp = w.now.Unix()
	}
	if q.nonce == "" {
		q.nonce, _ = auth.NewNonce()
	}
	signedBody, signedPath := q.body, q.path
	if q.signedBody != nil {
		signedBody = q.signedBody
	}
	if q.signedPath != "" {
		signedPath = q.signedPath
	}
	ts := strconv.FormatInt(q.timestamp, 10)
	sig, err := auth.Sign(q.key, auth.Canonical("POST", signedPath, ts, q.nonce, q.deviceID, signedBody))
	if err != nil {
		w.t.Fatal(err)
	}
	r := httptest.NewRequest("POST", q.path, bytes.NewReader(q.body))
	if q.deviceID != "" {
		r.Header.Set(auth.HeaderDevice, q.deviceID)
	}
	r.Header.Set(auth.HeaderTimestamp, ts)
	r.Header.Set(auth.HeaderNonce, q.nonce)
	r.Header.Set(auth.HeaderSignature, sig)
	if q.mutate != nil {
		q.mutate(r)
	}
	return w.do(r)
}

func (w *world) do(r *http.Request) (int, map[string]any) {
	w.t.Helper()
	rec := httptest.NewRecorder()
	w.handler.ServeHTTP(rec, r)
	var body map[string]any
	if strings.HasPrefix(rec.Header().Get("Content-Type"), "application/json") {
		if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
			w.t.Fatalf("response is not JSON: %q", rec.Body.String())
		}
	}
	return rec.Code, body
}

func (w *world) token(name string) string {
	w.t.Helper()
	token, hash, err := auth.NewToken()
	if err != nil {
		w.t.Fatal(err)
	}
	if err := w.store.CreateToken(ctx, hash, name, w.now, 15*time.Minute); err != nil {
		w.t.Fatal(err)
	}
	return token
}

func enrollBody(t *testing.T, token string, pub any) []byte {
	t.Helper()
	der, err := x509.MarshalPKIXPublicKey(pub)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := json.Marshal(map[string]any{"token": token, "public_key": b64.EncodeToString(der), "attestation": []string{b64.EncodeToString([]byte("cert"))}})
	return body
}

// enroll enrolls a fresh device and returns its ID and key.
func (w *world) enroll() (string, *ecdsa.PrivateKey) {
	w.t.Helper()
	key := newKey(w.t)
	status, body := w.send(request{path: "/v1/enroll", key: key, body: enrollBody(w.t, w.token("pixel"), &key.PublicKey)})
	if status != 200 {
		w.t.Fatalf("enroll: %d %v", status, body)
	}
	return body["device_id"].(string), key
}

func report(score int) []byte {
	return []byte(`{"schema":1,"sent_at":1798000000,"app_version":"0.1.0","android":{"sdk":37,"security_patch":"2026-12-05"},` +
		`"posture":{"score":` + strconv.Itoa(score) + `,"items":[{"id":"usb_debugging","state":"fail","severity":"high"}]},` +
		`"apps":{"total":142,"risky":[{"package":"com.example.app","access":["accessibility","overlay"],"access_basis":"granted","source":"sideload"}]}}`)
}

func (w *world) checkins(deviceID string) int {
	w.t.Helper()
	n, err := w.store.CheckinCount(ctx, deviceID)
	if err != nil {
		w.t.Fatal(err)
	}
	return n
}

// refused asserts a generic 401 that discloses nothing.
func (w *world) refused(what string, status int, body map[string]any) {
	w.t.Helper()
	if status != 401 {
		w.t.Errorf("%s: status %d, want 401", what, status)
		return
	}
	if len(body) != 1 || body["error"] != "unauthorized" {
		w.t.Errorf("%s: a refusal must say only \"unauthorized\", got %v", what, body)
	}
}

func (w *world) failures() map[string]int {
	w.t.Helper()
	rows, err := w.store.Failures(ctx)
	if err != nil {
		w.t.Fatal(err)
	}
	out := map[string]int{}
	for _, f := range rows {
		out[f.Reason] += f.Count
	}
	return out
}

func TestHealth(t *testing.T) {
	w := newWorld(t)
	rec := httptest.NewRecorder()
	w.handler.ServeHTTP(rec, httptest.NewRequest("GET", "/healthz", nil))
	if rec.Code != 200 || rec.Body.String() != "ok\n" {
		t.Fatalf("healthz: %d %q", rec.Code, rec.Body.String())
	}
	for _, r := range []*http.Request{
		httptest.NewRequest("GET", "/v1/checkin", nil),
		httptest.NewRequest("GET", "/v1/enroll", nil),
		httptest.NewRequest("GET", "/admin", nil),
		httptest.NewRequest("GET", "/", nil),
		httptest.NewRequest("POST", "/healthz", nil),
	} {
		if status, _ := w.do(r); status != 404 && status != 405 {
			t.Errorf("%s %s: status %d, want 404 or 405", r.Method, r.URL.Path, status)
		}
	}
}

func TestEnrollAndCheckIn(t *testing.T) {
	w := newWorld(t)
	key := newKey(t)
	status, body := w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, w.token("pixel"), &key.PublicKey)})
	if status != 200 {
		t.Fatalf("enroll: %d %v", status, body)
	}
	id := body["device_id"].(string)
	if !auth.ValidDeviceID(id) || body["server_time"] != float64(w.now.Unix()) || body["interval_seconds"] != float64(3600) {
		t.Fatalf("enroll response: %v", body)
	}
	device, err := w.store.Device(ctx, id)
	if err != nil || device.Name != "pixel" {
		t.Fatalf("stored device: %+v, %v (the name comes from the token)", device, err)
	}

	w.now = w.now.Add(time.Minute)
	status, body = w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(86)})
	if status != 200 {
		t.Fatalf("check-in: %d %v", status, body)
	}
	commands, ok := body["commands"].([]any)
	if !ok || len(commands) != 0 || body["interval_seconds"] != float64(3600) || body["server_time"] != float64(w.now.Unix()) {
		t.Errorf("check-in response: %v", body)
	}
	device, _ = w.store.Device(ctx, id)
	if w.checkins(id) != 1 || device.LastScore == nil || *device.LastScore != 86 {
		t.Errorf("check-in not stored: count %d, device %+v", w.checkins(id), device)
	}
	if len(w.failures()) != 0 {
		t.Errorf("no failures expected, have %v", w.failures())
	}
}

func TestEnrollRefusals(t *testing.T) {
	w := newWorld(t)
	key, other := newKey(t), newKey(t)

	status, body := w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", &key.PublicKey)})
	w.refused("unknown token", status, body)

	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, "short", &key.PublicKey)})
	w.refused("malformed token", status, body)

	// Signed by a key other than the one being enrolled: no proof of possession.
	token := w.token("pixel")
	status, body = w.send(request{path: "/v1/enroll", key: other, body: enrollBody(t, token, &key.PublicKey)})
	w.refused("signature by another key", status, body)

	// A failed attempt does not burn the token; the real phone can still use it.
	rsaKey, _ := rsa.GenerateKey(rand.Reader, 2048)
	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &rsaKey.PublicKey)})
	w.refused("RSA key", status, body)
	p384, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &p384.PublicKey)})
	w.refused("P-384 key", status, body)

	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &key.PublicKey),
		mutate: func(r *http.Request) { r.Header.Set(auth.HeaderDevice, strings.Repeat("0", 32)) }})
	w.refused("device header on enroll", status, body)

	status, _ = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &key.PublicKey)})
	if status != 200 {
		t.Fatalf("the token should still work after refused attempts, got %d", status)
	}

	// Used once: the same token, even with the same key, is refused.
	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &key.PublicKey)})
	w.refused("reused token", status, body)

	// Expired: one second past its 15 minutes.
	late := w.token("pixel")
	w.now = w.now.Add(15*time.Minute + time.Second)
	status, body = w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, late, &key.PublicKey)})
	w.refused("expired token", status, body)

	if devices, _ := w.store.Devices(ctx); len(devices) != 1 {
		t.Errorf("want exactly one device after all that, have %d", len(devices))
	}
	// A body that is not JSON gets the same generic refusal, and is counted.
	status, body = w.send(request{path: "/v1/enroll", key: key, body: []byte("not json")})
	w.refused("junk body", status, body)

	f := w.failures()
	if f[reasonBadToken] != 3 || f[reasonTokenReused] != 1 || f[reasonBadSignature] != 1 || f[reasonBadKey] != 2 ||
		f[reasonMalformed] != 1 || f[reasonMalformedBody] != 1 {
		t.Errorf("failure counters: %v", f)
	}
	devices, _ := w.store.Devices(ctx)
	if devices[0].EnrolledFrom != "192.0.2.1" {
		t.Errorf("the source address of the enrollment was not stored: %+v", devices[0])
	}
}

func TestCheckinRefusals(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	stranger := newKey(t)
	good := func() request { return request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)} }

	// Wrong key.
	q := good()
	q.key = stranger
	status, body := w.send(q)
	w.refused("wrong key", status, body)

	// Body changed after signing.
	q = good()
	q.signedBody = report(10)
	status, body = w.send(q)
	w.refused("tampered body", status, body)

	// Signature made for another path or with a query string that was not sent.
	q = good()
	q.signedPath = "/v1/enroll"
	status, body = w.send(q)
	w.refused("signature for another path", status, body)
	q = good()
	q.path, q.signedPath = "/v1/checkin?x=1", "/v1/checkin"
	status, body = w.send(q)
	w.refused("query string not covered by the signature", status, body)

	// Unknown device, with an otherwise valid signature.
	q = good()
	q.deviceID = strings.Repeat("0", 32)
	status, body = w.send(q)
	w.refused("unknown device", status, body)

	// A second device's key cannot speak for the first.
	id2, key2 := w.enroll()
	q = good()
	q.key = key2
	status, body = w.send(q)
	w.refused("another device's key", status, body)
	if id2 == id {
		t.Fatal("two devices got the same ID")
	}

	// The path must be signed exactly as it is sent. A percent-encoded path
	// reaches the same handler, so it is only accepted when signed that way.
	q = good()
	q.path, q.signedPath = "/v1/%63heckin", "/v1/checkin"
	status, body = w.send(q)
	w.refused("percent-encoded path signed in its plain form", status, body)
	q = good()
	q.path = "/v1/%63heckin"
	if status, _ := w.send(q); status != 200 {
		t.Errorf("percent-encoded path signed as sent: %d, want 200", status)
	}

	// Missing or malformed headers.
	for _, name := range []string{auth.HeaderDevice, auth.HeaderTimestamp, auth.HeaderNonce, auth.HeaderSignature} {
		q = good()
		q.mutate = func(r *http.Request) { r.Header.Del(name) }
		status, body = w.send(q)
		w.refused("without "+name, status, body)
	}
	q = good()
	q.mutate = func(r *http.Request) { r.Header.Set(auth.HeaderSignature, "AAAA") }
	status, body = w.send(q)
	w.refused("garbage signature", status, body)

	if w.checkins(id) != 1 {
		t.Fatalf("no refused request may be stored; have %d check-ins, want the one accepted above", w.checkins(id))
	}
	f := w.failures()
	if f[reasonBadSignature] != 7 || f[reasonUnknownDevice] != 1 || f[reasonMalformed] != 4 {
		t.Errorf("failure counters: %v", f)
	}
	// The unknown device ID, which the sender chose, was not stored.
	rows, _ := w.store.Failures(ctx)
	for _, row := range rows {
		if row.Reason == reasonUnknownDevice && row.DeviceID != "" {
			t.Errorf("a made-up device ID was stored: %q", row.DeviceID)
		}
	}
}

func TestStaleTimestamps(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	for offset, wantOK := range map[int64]bool{0: true, 300: true, -300: true, 301: false, -301: false, -86400: false, 86400: false} {
		status, body := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90), timestamp: w.now.Unix() + offset})
		switch {
		case wantOK && status != 200:
			t.Errorf("offset %d: status %d, want 200", offset, status)
		case !wantOK:
			// The one disclosure: the server's time, so the app can report a wrong clock.
			if status != 401 || body["error"] != "unauthorized" || body["server_time"] != float64(w.now.Unix()) || len(body) != 2 {
				t.Errorf("offset %d: %d %v, want 401 with server_time only", offset, status, body)
			}
		}
	}
	if w.checkins(id) != 3 || w.failures()[reasonStale] != 4 {
		t.Errorf("stored %d check-ins, failures %v", w.checkins(id), w.failures())
	}

	// Only a sender whose signature verifies is told the time. A stranger
	// with a stale timestamp learns nothing, not even that the device exists.
	stranger := newKey(t)
	status, body := w.send(request{path: "/v1/checkin", deviceID: id, key: stranger, body: report(90), timestamp: w.now.Unix() - 301})
	w.refused("stale and signed by a stranger", status, body)
	status, body = w.send(request{path: "/v1/checkin", deviceID: strings.Repeat("0", 32), key: stranger, body: report(90), timestamp: w.now.Unix() - 301})
	w.refused("stale, for a device that does not exist", status, body)

	// Enrollment obeys the same window, with the same rule about the time.
	fresh := newKey(t)
	token := w.token("p")
	status, body = w.send(request{path: "/v1/enroll", key: fresh, body: enrollBody(t, token, &fresh.PublicKey), timestamp: w.now.Unix() - 301})
	if status != 401 || body["server_time"] == nil {
		t.Errorf("stale enroll with a valid token and key: %d %v", status, body)
	}
	status, body = w.send(request{path: "/v1/enroll", key: stranger, body: enrollBody(t, token, &fresh.PublicKey), timestamp: w.now.Unix() - 301})
	w.refused("stale enroll signed by another key", status, body)
	if status, _ := w.send(request{path: "/v1/enroll", key: fresh, body: enrollBody(t, token, &fresh.PublicKey)}); status != 200 {
		t.Error("a stale attempt must not use the token up")
	}
}

func TestReplay(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	id2, key2 := w.enroll()
	nonce, _ := auth.NewNonce()
	sentAt := w.now.Unix()
	q := request{path: "/v1/checkin", deviceID: id, key: key, body: report(90), nonce: nonce, timestamp: sentAt}

	if status, _ := w.send(q); status != 200 {
		t.Fatalf("first use: %d", status)
	}
	status, body := w.send(q)
	w.refused("same nonce again", status, body)

	// Still refused at the far edge of the window, and after a purge in between:
	// the nonce outlives the period in which its timestamp is acceptable.
	w.now = w.now.Add(300 * time.Second)
	if _, err := w.store.Purge(ctx, w.now, 90*24*time.Hour); err != nil {
		t.Fatal(err)
	}
	status, body = w.send(q)
	w.refused("replay at the edge of the window", status, body)

	// The nonce is kept well past the window. So a purge that runs late, or
	// with a clock that is ahead, between the timestamp check and the nonce
	// check of a replay does not let the replay through.
	if r, _ := w.store.Purge(ctx, w.now.Add(30*time.Minute), 90*24*time.Hour); r.Nonces != 0 {
		t.Error("a nonce must outlive its timestamp window by a wide margin")
	}
	status, body = w.send(q)
	w.refused("replay at the edge of the window, after a purge with a clock that is ahead", status, body)

	// Past the window the timestamp refuses it, whatever happened to the nonce.
	w.now = w.now.Add(2 * time.Second)
	status, body = w.send(q)
	if status != 401 || body["server_time"] == nil {
		t.Errorf("replay after the window: %d %v, want a stale-timestamp refusal", status, body)
	}
	// Only long after that is the nonce forgotten.
	if r, _ := w.store.Purge(ctx, w.now.Add(NonceMargin), 90*24*time.Hour); r.Nonces != 1 {
		t.Errorf("the nonce should be purged an hour past its window, purged %d", r.Nonces)
	}

	// The same nonce from a different device is not a replay.
	if status, _ := w.send(request{path: "/v1/checkin", deviceID: id2, key: key2, body: report(70), nonce: nonce}); status != 200 {
		t.Errorf("same nonce, other device: %d", status)
	}
	if w.checkins(id) != 1 || w.checkins(id2) != 1 || w.failures()[reasonReplay] != 3 {
		t.Errorf("stored %d and %d, failures %v", w.checkins(id), w.checkins(id2), w.failures())
	}
}

func TestRevokedDevice(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	if status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)}); status != 200 {
		t.Fatal("check-in before revocation should work")
	}
	if err := w.store.Revoke(ctx, id, w.now); err != nil {
		t.Fatal(err)
	}
	status, body := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)})
	w.refused("revoked device", status, body)
	if w.checkins(id) != 1 || w.failures()[reasonRevoked] != 1 {
		t.Errorf("stored %d, failures %v", w.checkins(id), w.failures())
	}
}

func TestInvalidReportIsRefusedAfterAuthentication(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	bad := map[string]string{
		"not JSON":           `nope`,
		"two values":         string(report(90)) + `{}`,
		"wrong schema":       `{"schema":2,"app_version":"1","posture":{"score":90}}`,
		"no score":           `{"schema":1,"app_version":"1","posture":{}}`,
		"score too high":     `{"schema":1,"app_version":"1","posture":{"score":101}}`,
		"score negative":     `{"schema":1,"app_version":"1","posture":{"score":-1}}`,
		"no app version":     `{"schema":1,"posture":{"score":90}}`,
		"bad state":          `{"schema":1,"app_version":"1","posture":{"score":90,"items":[{"id":"x","state":"maybe","severity":"high"}]}}`,
		"bad severity":       `{"schema":1,"app_version":"1","posture":{"score":90,"items":[{"id":"x","state":"pass","severity":"extreme"}]}}`,
		"item id with space": `{"schema":1,"app_version":"1","posture":{"score":90,"items":[{"id":"x y","state":"pass","severity":"high"}]}}`,
		"duplicate item":     `{"schema":1,"app_version":"1","posture":{"score":90,"items":[{"id":"x","state":"pass","severity":"high"},{"id":"x","state":"fail","severity":"high"}]}}`,
		"bad package name":   `{"schema":1,"app_version":"1","posture":{"score":90},"apps":{"total":1,"risky":[{"package":"a b","source":"play"}]}}`,
		"access, no basis":   `{"schema":1,"app_version":"1","posture":{"score":90},"apps":{"total":1,"risky":[{"package":"a.b","access":["overlay"],"source":"play"}]}}`,
	}
	for name, body := range bad {
		status, reply := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: []byte(body)})
		if status != 400 || reply["error"] == nil {
			t.Errorf("%s: %d %v, want 400", name, status, reply)
		}
	}
	if w.checkins(id) != 0 {
		t.Errorf("an invalid report must not be stored; have %d", w.checkins(id))
	}
	// Sending the very same refused request again gets the same answer: it
	// stored nothing, so there is nothing to replay.
	again := request{path: "/v1/checkin", deviceID: id, key: key, body: []byte(`{"schema":2}`), nonce: "AAECAwQFBgcICQoLDA0ODw"}
	for i := 0; i < 3; i++ {
		if status, _ := w.send(again); status != 400 {
			t.Errorf("repeat %d of an invalid report: %d, want 400", i, status)
		}
	}
	// The minimal valid report is accepted.
	status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: []byte(`{"schema":1,"app_version":"0.1.0","posture":{"score":0}}`)})
	if status != 200 {
		t.Errorf("minimal report: %d", status)
	}
}

func TestBodyCap(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	big := bytes.Repeat([]byte(" "), MaxBodyBytes+1)
	status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: big})
	if status != http.StatusRequestEntityTooLarge {
		t.Errorf("oversized body: %d, want 413", status)
	}
	// Exactly at the cap it is read (and then refused as a report, not as too large).
	atCap := append(report(90), bytes.Repeat([]byte(" "), MaxBodyBytes-len(report(90)))...)
	status, _ = w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: atCap})
	if status != 200 {
		t.Errorf("body at the cap: %d, want 200", status)
	}
}

func TestJunkFromThePhonesAddressCannotSilenceThePhone(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	w.limits(NewRateLimiter(0.1, 3), NewRateLimiter(1000, 1000))
	stranger := newKey(t)
	junk := func() int {
		status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: stranger, body: report(1)})
		return status
	}

	// Another app on the phone has the same source address as homeshield.
	// It sends rubbish: the first few are refused and counted, the rest are
	// turned away without touching the database.
	statuses := []int{}
	for i := 0; i < 6; i++ {
		statuses = append(statuses, junk())
	}
	if got := fmt.Sprint(statuses); got != "[401 401 401 429 429 429]" {
		t.Fatalf("junk statuses %s, want three counted refusals then 429", got)
	}
	if n := w.failures()[reasonBadSignature]; n != 3 {
		t.Errorf("%d failures counted, want 3: the rest must not be written", n)
	}

	// The real phone, from that same address, is not affected at all.
	for i := 0; i < 5; i++ {
		if status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)}); status != 200 {
			t.Fatalf("signed check-in %d while junk is being limited: %d, want 200", i, status)
		}
		junk()
	}
	// Nor is an enrollment.
	fresh := newKey(t)
	if status, _ := w.send(request{path: "/v1/enroll", key: fresh, body: enrollBody(t, w.token("second"), &fresh.PublicKey)}); status != 200 {
		t.Errorf("enrollment while junk is being limited: %d, want 200", status)
	}

	// Another address has its own allowance, and the allowance refills.
	r := httptest.NewRequest("POST", "/v1/checkin", nil)
	r.RemoteAddr = "10.8.0.9:1234"
	if status, _ := w.do(r); status != 401 {
		t.Errorf("junk from another address: %d, want 401 (its own allowance)", status)
	}
	w.now = w.now.Add(10 * time.Second)
	if status := junk(); status != 401 {
		t.Errorf("junk after the allowance refilled: %d, want 401", status)
	}
}

func TestALoopingDeviceCannotFillTheDisk(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	id2, key2 := w.enroll()
	w.limits(NewRateLimiter(1000, 1000), NewRateLimiter(1, 3))

	statuses := []int{}
	for i := 0; i < 5; i++ {
		status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)})
		statuses = append(statuses, status)
	}
	if got := fmt.Sprint(statuses); got != "[200 200 200 429 429]" {
		t.Fatalf("statuses %s, want three stored then 429", got)
	}
	if w.checkins(id) != 3 {
		t.Errorf("stored %d reports, want 3", w.checkins(id))
	}
	// The limit is per device, and it refills.
	if status, _ := w.send(request{path: "/v1/checkin", deviceID: id2, key: key2, body: report(90)}); status != 200 {
		t.Errorf("another device: %d, want 200", status)
	}
	w.now = w.now.Add(2 * time.Second)
	for i, want := range []int{200, 200, 429} {
		if status, _ := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(90)}); status != want {
			t.Errorf("after refill, request %d: %d, want %d", i, status, want)
		}
	}
}

func TestLogsCarryNoBodiesOrSecrets(t *testing.T) {
	w := newWorld(t)
	key := newKey(t)
	token := w.token("pixel")
	w.send(request{path: "/v1/enroll", key: key, body: enrollBody(t, token, &key.PublicKey)})
	id, key2 := w.enroll()
	w.send(request{path: "/v1/checkin", deviceID: id, key: key2, body: report(86)})
	w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: report(86)})

	logs := w.logs.String()
	for _, secret := range []string{token, "com.example.app", "usb_debugging", "security_patch"} {
		if strings.Contains(logs, secret) {
			t.Errorf("the log contains %q", secret)
		}
	}
	for _, expected := range []string{`"endpoint":"checkin"`, `"status":401`, `"reason":"bad_signature"`, `"device":"` + id + `"`} {
		if !strings.Contains(logs, expected) {
			t.Errorf("the log lacks %s:\n%s", expected, logs)
		}
	}
}

// posture builds a report with one critical check in the given state.
func posture(score int, lockState string, risky string) []byte {
	return []byte(`{"schema":1,"sent_at":1798000000,"app_version":"0.1.0",` +
		`"posture":{"score":` + strconv.Itoa(score) + `,"items":[{"id":"screen_lock","state":"` + lockState + `","severity":"critical"}]},` +
		`"apps":{"total":10,"risky":[` + risky + `]}}`)
}

func (w *world) alerts() []store.StoredAlert {
	w.t.Helper()
	list, err := w.store.Alerts(ctx, 100)
	if err != nil {
		w.t.Fatal(err)
	}
	return list
}

func TestCheckinsRaiseAlertsAndWakeDelivery(t *testing.T) {
	w := newWorld(t)
	id, key := w.enroll()
	if list := w.alerts(); len(list) != 1 || list[0].Rule != "device_event" || !strings.Contains(list[0].Body, "192.0.2.1") {
		t.Fatalf("enrollment must store an alert that says where it came from: %+v", list)
	}
	if w.wakes != 1 {
		t.Fatalf("enrollment woke delivery %d times, want 1", w.wakes)
	}
	send := func(body []byte) {
		t.Helper()
		w.now = w.now.Add(time.Hour)
		if status, reply := w.send(request{path: "/v1/checkin", deviceID: id, key: key, body: body}); status != 200 {
			t.Fatalf("check-in: %d %v", status, reply)
		}
	}

	// A healthy first report and an unchanged second one: nothing new.
	send(posture(100, "pass", ""))
	send(posture(100, "pass", ""))
	if len(w.alerts()) != 1 || w.wakes != 1 {
		t.Fatalf("healthy reports raised alerts: %d alerts, %d wakes", len(w.alerts()), w.wakes)
	}

	// The lock screen goes, and an app with accessibility access appears.
	send(posture(55, "fail", `{"package":"com.example.spy","access":["accessibility"],"access_basis":"granted","source":"sideload"}`))
	list := w.alerts()
	if len(list) != 3 || w.wakes != 2 {
		t.Fatalf("a degraded report: %d alerts, %d wakes; want 3 and 2", len(list), w.wakes)
	}
	if list[1].Rule != "posture_drop" || list[1].Priority != 5 || list[1].Title != "pixel: screen_lock now fails" {
		t.Errorf("posture alert: %+v", list[1])
	}
	if list[0].Rule != "risky_app_new" || !strings.Contains(list[0].Body, "com.example.spy") {
		t.Errorf("app alert: %+v", list[0])
	}

	// The same degraded report again: told once, not once per check-in.
	send(posture(55, "fail", `{"package":"com.example.spy","access":["accessibility"],"access_basis":"granted","source":"sideload"}`))
	if len(w.alerts()) != 3 || w.wakes != 2 {
		t.Fatalf("a repeated report raised more: %d alerts, %d wakes", len(w.alerts()), w.wakes)
	}

	// A refused request raises nothing, whatever it says.
	w.now = w.now.Add(time.Hour)
	status, reply := w.send(request{path: "/v1/checkin", deviceID: id, key: newKey(t), body: posture(100, "pass", "")})
	w.refused("wrong key", status, reply)
	if len(w.alerts()) != 3 || w.wakes != 2 {
		t.Fatalf("a refused request raised alerts: %d alerts, %d wakes", len(w.alerts()), w.wakes)
	}

	send(posture(100, "pass", ""))
	list = w.alerts()
	if len(list) != 4 || list[0].Title != "pixel: screen_lock recovered" || list[0].Priority != 2 || w.wakes != 3 {
		t.Fatalf("recovery: %d alerts, newest %+v, %d wakes", len(list), list[0], w.wakes)
	}
}
