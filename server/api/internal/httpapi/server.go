// Package httpapi is the HTTP surface of the homeshield API: health,
// enrollment and check-in. See docs/ARCHITECTURE.md sections 2.6, 3, 4 and 5.
package httpapi

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
)

// MaxBodyBytes caps every request body.
const MaxBodyBytes = 256 * 1024

// maxAttestationCerts bounds the stored attestation chain.
const maxAttestationCerts = 10

// Store is what the handlers need from the database.
type Store interface {
	TokenDeviceName(ctx context.Context, hash []byte, now time.Time) (string, error)
	Enroll(ctx context.Context, tokenHash []byte, deviceID string, publicKey []byte, attestationJSON, from string, now time.Time) (store.Device, error)
	Device(ctx context.Context, id string) (store.Device, error)
	RecordCheckin(ctx context.Context, deviceID, nonce string, nonceExpires time.Time, report alerts.Report, payload string, now time.Time) (alertsRaised int, err error)
	CountFailure(ctx context.Context, reason, deviceID string, now time.Time) error
}

// Config is everything the handler needs.
type Config struct {
	Store    Store
	Now      func() time.Time
	Interval time.Duration // check-in interval told to the phone
	// FailureLimiter bounds, per source address, how many refused requests
	// are counted in the database. It never refuses a request that
	// authenticates: every app on the phone shares the phone's tunnel
	// address, so a limit applied before authentication would let any of
	// them silence the real check-ins.
	FailureLimiter *RateLimiter
	// DeviceLimiter bounds, per device, how many authenticated reports are
	// stored, so a looping client cannot fill the disk.
	DeviceLimiter *RateLimiter
	// AlertsRaised is called after a request stored new alerts, so that
	// they are pushed at once instead of at the next timer tick. May be nil.
	AlertsRaised func()
	Log          *slog.Logger
}

type api struct {
	Config
}

// New returns the API's handler.
func New(cfg Config) http.Handler {
	a := &api{cfg}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", a.health)
	mux.Handle("POST /v1/enroll", a.limited("enroll", a.enroll))
	mux.Handle("POST /v1/checkin", a.limited("checkin", a.checkin))
	return mux
}

func (a *api) health(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	io.WriteString(w, "ok\n")
}

// outcome is what a handler reports for the access log.
type outcome struct {
	status   int
	deviceID string // set only once the device is known to exist
	reason   string // why it failed; empty on success
}

// call is one request as the handlers see it.
type call struct {
	w    http.ResponseWriter
	r    *http.Request
	body []byte
	from string // source address, without the port
}

type handler func(c call) outcome

// limited applies the body cap, then logs the outcome. Bodies are never
// logged.
func (a *api) limited(endpoint string, h handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil {
			host = r.RemoteAddr
		}
		var out outcome
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, MaxBodyBytes))
		if err != nil {
			var tooBig *http.MaxBytesError
			if errors.As(err, &tooBig) {
				out = outcome{status: http.StatusRequestEntityTooLarge, reason: "body_too_large"}
			} else {
				out = outcome{status: http.StatusBadRequest, reason: "body_unreadable"}
			}
			writeJSON(w, out.status, map[string]any{"error": "request body rejected"})
		} else {
			out = h(call{w: w, r: r, body: body, from: host})
		}
		level := slog.LevelInfo
		if out.status >= 400 {
			level = slog.LevelWarn
		}
		a.Log.Log(r.Context(), level, "request",
			"endpoint", endpoint, "status", out.status, "device", out.deviceID, "reason", out.reason, "source", host)
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	json.NewEncoder(w).Encode(v)
}

// deny answers 401 without saying why, and counts the failure. Once a source
// address has used up its allowance of counted failures, further ones get a
// 429 and are not written to the database.
//
// tellTime adds the server's time to the answer. It is set only for a stale
// timestamp on a request whose signature verified, so the app can say that
// the phone's clock is wrong. Nobody else is told anything.
func (a *api) deny(c call, reason, knownDeviceID string, tellTime bool) outcome {
	now := a.Now()
	if !a.FailureLimiter.Allow(c.from, now) {
		return a.tooMany(c, knownDeviceID)
	}
	if err := a.Store.CountFailure(c.r.Context(), reason, knownDeviceID, now); err != nil {
		a.Log.Error("could not count an authentication failure", "error", err.Error())
	}
	body := map[string]any{"error": "unauthorized"}
	if tellTime {
		body["server_time"] = now.Unix()
	}
	writeJSON(c.w, http.StatusUnauthorized, body)
	return outcome{status: http.StatusUnauthorized, deviceID: knownDeviceID, reason: reason}
}

func (a *api) tooMany(c call, deviceID string) outcome {
	c.w.Header().Set("Retry-After", "30")
	writeJSON(c.w, http.StatusTooManyRequests, map[string]any{"error": "too many requests"})
	return outcome{status: http.StatusTooManyRequests, deviceID: deviceID, reason: "rate_limited"}
}

func (a *api) fail(c call, status int, reason, message, deviceID string) outcome {
	writeJSON(c.w, status, map[string]any{"error": message})
	return outcome{status: status, deviceID: deviceID, reason: reason}
}

func (a *api) serverError(c call, err error, deviceID string) outcome {
	a.Log.Error("request failed", "error", err.Error())
	return a.fail(c, http.StatusInternalServerError, "server_error", "server error", deviceID)
}

// NonceMargin is how much longer a nonce is remembered than its timestamp
// stays acceptable. It is far longer than any stall between checking a
// request's timestamp and recording its nonce, and than any small backward
// step of the server's clock.
const NonceMargin = time.Hour

// Reasons recorded for a refused request.
const (
	reasonMalformed     = "malformed_headers"
	reasonMalformedBody = "malformed_body"
	reasonStale         = "stale_timestamp"
	reasonBadToken      = "bad_token"
	reasonTokenReused   = "token_reused"
	reasonBadKey        = "bad_public_key"
	reasonBadSignature  = "bad_signature"
	reasonUnknownDevice = "unknown_device"
	reasonRevoked       = "revoked_device"
	reasonReplay        = "replayed_nonce"
)

var b64 = base64.RawURLEncoding

type enrollRequest struct {
	Token       string   `json:"token"`
	PublicKey   string   `json:"public_key"`  // base64url DER SubjectPublicKeyInfo
	Attestation []string `json:"attestation"` // base64url DER certificates, leaf first
}

func (a *api) enroll(c call) outcome {
	ctx, r := c.r.Context(), c.r
	headers, err := auth.ParseHeaders(r.Header, false)
	if err != nil {
		return a.deny(c, reasonMalformed, "", false)
	}
	var req enrollRequest
	if err := json.Unmarshal(c.body, &req); err != nil {
		return a.deny(c, reasonMalformedBody, "", false)
	}
	now := a.Now()
	tokenHash, err := auth.HashToken(req.Token)
	if err != nil {
		return a.deny(c, reasonBadToken, "", false)
	}
	if _, err := a.Store.TokenDeviceName(ctx, tokenHash, now); err != nil {
		return a.tokenRefused(c, err)
	}

	keyDER, err := b64.Strict().DecodeString(req.PublicKey)
	if err != nil {
		return a.deny(c, reasonBadKey, "", false)
	}
	pub, err := auth.ParsePublicKey(keyDER)
	if err != nil {
		return a.deny(c, reasonBadKey, "", false)
	}
	// Proof that the sender holds the private half of the key it enrolls.
	canonical := auth.Canonical(r.Method, r.RequestURI, headers.TimestampRaw, headers.Nonce, "", c.body)
	if err := auth.Verify(pub, canonical, headers.Signature); err != nil {
		return a.deny(c, reasonBadSignature, "", false)
	}
	// The sender holds a valid token and the key: it may be told the time.
	if err := auth.CheckTimestamp(headers.Timestamp, now); err != nil {
		return a.deny(c, reasonStale, "", true)
	}

	if len(req.Attestation) > maxAttestationCerts {
		return a.fail(c, http.StatusBadRequest, "bad_body", "attestation chain is too long", "")
	}
	for _, cert := range req.Attestation {
		if _, err := b64.Strict().DecodeString(cert); err != nil {
			return a.fail(c, http.StatusBadRequest, "bad_body", "attestation chain is malformed", "")
		}
	}
	if req.Attestation == nil {
		req.Attestation = []string{}
	}
	attestation, err := json.Marshal(req.Attestation)
	if err != nil {
		return a.serverError(c, err, "")
	}

	deviceID, err := auth.NewDeviceID()
	if err != nil {
		return a.serverError(c, err, "")
	}
	device, err := a.Store.Enroll(ctx, tokenHash, deviceID, keyDER, string(attestation), c.from, now)
	if err != nil {
		// Lost a race with another request using the same token.
		return a.tokenRefused(c, err)
	}
	a.Log.Info("device enrolled", "device", device.ID, "name", device.Name, "source", c.from)
	a.alertsRaised()
	writeJSON(c.w, http.StatusOK, map[string]any{
		"device_id":        device.ID,
		"server_time":      now.Unix(),
		"interval_seconds": int64(a.Interval / time.Second),
	})
	return outcome{status: http.StatusOK, deviceID: device.ID}
}

func (a *api) alertsRaised() {
	if a.AlertsRaised != nil {
		a.AlertsRaised()
	}
}

// tokenRefused answers for a token that cannot be used. A token that was
// already used is counted under its own reason: if the owner did not use it,
// someone else did, and "admin devices" will show the extra device.
func (a *api) tokenRefused(c call, err error) outcome {
	switch {
	case errors.Is(err, store.ErrTokenUsed):
		return a.deny(c, reasonTokenReused, "", false)
	case errors.Is(err, store.ErrTokenUnusable):
		return a.deny(c, reasonBadToken, "", false)
	}
	return a.serverError(c, err, "")
}

func (a *api) checkin(c call) outcome {
	ctx, r := c.r.Context(), c.r
	// The order below is the order in docs/ARCHITECTURE.md section 4.
	headers, err := auth.ParseHeaders(r.Header, true)
	if err != nil {
		return a.deny(c, reasonMalformed, "", false)
	}
	device, err := a.Store.Device(ctx, headers.DeviceID)
	if errors.Is(err, store.ErrNotFound) {
		return a.deny(c, reasonUnknownDevice, "", false)
	} else if err != nil {
		return a.serverError(c, err, "")
	}
	if device.Revoked() {
		return a.deny(c, reasonRevoked, device.ID, false)
	}
	pub, err := auth.ParsePublicKey(device.PublicKey)
	if err != nil {
		return a.serverError(c, errors.New("stored public key is unreadable"), device.ID)
	}
	canonical := auth.Canonical(r.Method, r.RequestURI, headers.TimestampRaw, headers.Nonce, device.ID, c.body)
	if err := auth.Verify(pub, canonical, headers.Signature); err != nil {
		return a.deny(c, reasonBadSignature, device.ID, false)
	}

	// From here on the request is known to come from the enrolled key.
	now := a.Now()
	if err := auth.CheckTimestamp(headers.Timestamp, now); err != nil {
		return a.deny(c, reasonStale, device.ID, true)
	}
	if !a.DeviceLimiter.Allow(device.ID, now) {
		return a.tooMany(c, device.ID)
	}
	report, err := ParseReport(c.body)
	if err != nil {
		// Nothing is stored, the nonce included: sending it again gets the
		// same answer.
		return a.fail(c, http.StatusBadRequest, "bad_report", err.Error(), device.ID)
	}
	// The nonce is remembered for longer than its timestamp is acceptable.
	nonceExpires := time.Unix(headers.Timestamp, 0).Add(auth.MaxSkew + NonceMargin)
	raised, err := a.Store.RecordCheckin(ctx, device.ID, headers.Nonce, nonceExpires, report.ForAlerts(), string(c.body), now)
	switch {
	case errors.Is(err, store.ErrReplay):
		return a.deny(c, reasonReplay, device.ID, false)
	case errors.Is(err, store.ErrRevoked):
		return a.deny(c, reasonRevoked, device.ID, false)
	case err != nil:
		return a.serverError(c, err, device.ID)
	}
	if raised > 0 {
		a.alertsRaised()
	}
	writeJSON(c.w, http.StatusOK, map[string]any{
		"server_time":      now.Unix(),
		"interval_seconds": int64(a.Interval / time.Second),
		"commands":         []any{},
	})
	return outcome{status: http.StatusOK, deviceID: device.ID}
}
