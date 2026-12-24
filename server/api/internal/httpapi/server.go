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
	Enroll(ctx context.Context, tokenHash []byte, deviceID string, publicKey []byte, attestationJSON string, now time.Time) (store.Device, error)
	Device(ctx context.Context, id string) (store.Device, error)
	RecordCheckin(ctx context.Context, deviceID, nonce string, nonceExpires time.Time, score int, payload string, now time.Time) error
	CountFailure(ctx context.Context, reason, deviceID string, now time.Time) error
}

// Config is everything the handler needs.
type Config struct {
	Store    Store
	Now      func() time.Time
	Interval time.Duration // check-in interval told to the phone
	Limiter  *RateLimiter
	Log      *slog.Logger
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

type handler func(w http.ResponseWriter, r *http.Request, body []byte) outcome

// limited applies the rate limit and the body cap, then logs the outcome.
// Bodies are never logged.
func (a *api) limited(endpoint string, h handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil {
			host = r.RemoteAddr
		}
		var out outcome
		switch {
		case !a.Limiter.Allow(host, a.Now()):
			out = outcome{status: http.StatusTooManyRequests, reason: "rate_limited"}
			w.Header().Set("Retry-After", "10")
			writeJSON(w, out.status, map[string]any{"error": "too many requests"})
		default:
			body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, MaxBodyBytes))
			if err != nil {
				var tooBig *http.MaxBytesError
				if errors.As(err, &tooBig) {
					out = outcome{status: http.StatusRequestEntityTooLarge, reason: "body_too_large"}
				} else {
					out = outcome{status: http.StatusBadRequest, reason: "body_unreadable"}
				}
				writeJSON(w, out.status, map[string]any{"error": "request body rejected"})
				break
			}
			out = h(w, r, body)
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

// deny answers 401 without saying why, and counts the failure. Only a clock
// problem is disclosed, with the server's time, so the app can say so.
func (a *api) deny(w http.ResponseWriter, r *http.Request, reason, knownDeviceID string) outcome {
	now := a.Now()
	if err := a.Store.CountFailure(r.Context(), reason, knownDeviceID, now); err != nil {
		a.Log.Error("could not count an authentication failure", "error", err.Error())
	}
	body := map[string]any{"error": "unauthorized"}
	if reason == reasonStale {
		body["server_time"] = now.Unix()
	}
	writeJSON(w, http.StatusUnauthorized, body)
	return outcome{status: http.StatusUnauthorized, deviceID: knownDeviceID, reason: reason}
}

func (a *api) fail(w http.ResponseWriter, status int, reason, message, deviceID string) outcome {
	writeJSON(w, status, map[string]any{"error": message})
	return outcome{status: status, deviceID: deviceID, reason: reason}
}

func (a *api) serverError(w http.ResponseWriter, err error, deviceID string) outcome {
	a.Log.Error("request failed", "error", err.Error())
	return a.fail(w, http.StatusInternalServerError, "server_error", "server error", deviceID)
}

// Reasons recorded for a refused request.
const (
	reasonMalformed     = "malformed_headers"
	reasonStale         = "stale_timestamp"
	reasonBadToken      = "bad_token"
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

func (a *api) enroll(w http.ResponseWriter, r *http.Request, body []byte) outcome {
	ctx := r.Context()
	headers, err := auth.ParseHeaders(r.Header, false)
	if err != nil {
		return a.deny(w, r, reasonMalformed, "")
	}
	now := a.Now()
	if err := auth.CheckTimestamp(headers.Timestamp, now); err != nil {
		return a.deny(w, r, reasonStale, "")
	}

	var req enrollRequest
	if err := json.Unmarshal(body, &req); err != nil {
		return a.fail(w, http.StatusBadRequest, "bad_body", "body is not valid JSON of the expected shape", "")
	}
	tokenHash, err := auth.HashToken(req.Token)
	if err != nil {
		return a.deny(w, r, reasonBadToken, "")
	}
	if _, err := a.Store.TokenDeviceName(ctx, tokenHash, now); errors.Is(err, store.ErrTokenUnusable) {
		return a.deny(w, r, reasonBadToken, "")
	} else if err != nil {
		return a.serverError(w, err, "")
	}

	keyDER, err := b64.Strict().DecodeString(req.PublicKey)
	if err != nil {
		return a.deny(w, r, reasonBadKey, "")
	}
	pub, err := auth.ParsePublicKey(keyDER)
	if err != nil {
		return a.deny(w, r, reasonBadKey, "")
	}
	// Proof that the sender holds the private half of the key it enrolls.
	canonical := auth.Canonical(r.Method, r.RequestURI, headers.TimestampRaw, headers.Nonce, "", body)
	if err := auth.Verify(pub, canonical, headers.Signature); err != nil {
		return a.deny(w, r, reasonBadSignature, "")
	}

	if len(req.Attestation) > maxAttestationCerts {
		return a.fail(w, http.StatusBadRequest, "bad_body", "attestation chain is too long", "")
	}
	for _, cert := range req.Attestation {
		if _, err := b64.Strict().DecodeString(cert); err != nil {
			return a.fail(w, http.StatusBadRequest, "bad_body", "attestation chain is malformed", "")
		}
	}
	if req.Attestation == nil {
		req.Attestation = []string{}
	}
	attestation, err := json.Marshal(req.Attestation)
	if err != nil {
		return a.serverError(w, err, "")
	}

	deviceID, err := auth.NewDeviceID()
	if err != nil {
		return a.serverError(w, err, "")
	}
	device, err := a.Store.Enroll(ctx, tokenHash, deviceID, keyDER, string(attestation), now)
	if errors.Is(err, store.ErrTokenUnusable) {
		// Lost a race with another request using the same token.
		return a.deny(w, r, reasonBadToken, "")
	} else if err != nil {
		return a.serverError(w, err, "")
	}
	a.Log.Info("device enrolled", "device", device.ID, "name", device.Name)
	writeJSON(w, http.StatusOK, map[string]any{
		"device_id":        device.ID,
		"server_time":      now.Unix(),
		"interval_seconds": int64(a.Interval / time.Second),
	})
	return outcome{status: http.StatusOK, deviceID: device.ID}
}

func (a *api) checkin(w http.ResponseWriter, r *http.Request, body []byte) outcome {
	ctx := r.Context()
	// The order below is the order in docs/ARCHITECTURE.md section 4.
	headers, err := auth.ParseHeaders(r.Header, true)
	if err != nil {
		return a.deny(w, r, reasonMalformed, "")
	}
	device, err := a.Store.Device(ctx, headers.DeviceID)
	if errors.Is(err, store.ErrNotFound) {
		return a.deny(w, r, reasonUnknownDevice, "")
	} else if err != nil {
		return a.serverError(w, err, "")
	}
	if device.Revoked() {
		return a.deny(w, r, reasonRevoked, device.ID)
	}
	now := a.Now()
	if err := auth.CheckTimestamp(headers.Timestamp, now); err != nil {
		return a.deny(w, r, reasonStale, device.ID)
	}
	pub, err := auth.ParsePublicKey(device.PublicKey)
	if err != nil {
		return a.serverError(w, errors.New("stored public key is unreadable"), device.ID)
	}
	canonical := auth.Canonical(r.Method, r.RequestURI, headers.TimestampRaw, headers.Nonce, device.ID, body)
	if err := auth.Verify(pub, canonical, headers.Signature); err != nil {
		return a.deny(w, r, reasonBadSignature, device.ID)
	}

	// From here on the request is known to come from the enrolled key.
	report, err := ParseReport(body)
	if err != nil {
		return a.fail(w, http.StatusBadRequest, "bad_report", err.Error(), device.ID)
	}
	// A nonce must be remembered for as long as its timestamp is acceptable.
	nonceExpires := time.Unix(headers.Timestamp, 0).Add(auth.MaxSkew + time.Second)
	err = a.Store.RecordCheckin(ctx, device.ID, headers.Nonce, nonceExpires, *report.Posture.Score, string(body), now)
	switch {
	case errors.Is(err, store.ErrReplay):
		return a.deny(w, r, reasonReplay, device.ID)
	case errors.Is(err, store.ErrRevoked):
		return a.deny(w, r, reasonRevoked, device.ID)
	case err != nil:
		return a.serverError(w, err, device.ID)
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"server_time":      now.Unix(),
		"interval_seconds": int64(a.Interval / time.Second),
		"commands":         []any{},
	})
	return outcome{status: http.StatusOK, deviceID: device.ID}
}
