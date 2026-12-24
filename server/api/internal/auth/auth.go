// Package auth implements homeshield request signing, scheme "HS1".
// The format is specified in docs/ARCHITECTURE.md section 4 and pinned by
// testdata/signing-vectors.json, which the Android client must also satisfy.
//
// This package does no I/O. It parses, builds the canonical string and
// verifies signatures; the caller looks up devices and records nonces.
package auth

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const (
	// Scheme is the first line of every canonical string.
	Scheme = "HS1"

	HeaderDevice    = "X-HS-Device"
	HeaderTimestamp = "X-HS-Timestamp"
	HeaderNonce     = "X-HS-Nonce"
	HeaderSignature = "X-HS-Signature"

	// MaxSkew is how far a request's timestamp may be from server time.
	MaxSkew = 300 * time.Second

	// NonceBytes is the exact size of a nonce before encoding.
	NonceBytes = 16
	// DeviceIDBytes is the size of a device ID before hex encoding.
	DeviceIDBytes = 16
	// TokenBytes is the size of an enrollment token before encoding.
	TokenBytes = 32

	// A DER-encoded P-256 signature is at most 72 bytes.
	maxSignatureBytes = 72
)

// Errors returned by this package. The HTTP layer maps all of them to the
// same generic 401; the distinction is for logs and counters only.
var (
	ErrMalformed    = errors.New("malformed signing headers")
	ErrStale        = errors.New("timestamp outside the allowed window")
	ErrBadSignature = errors.New("signature does not verify")
	ErrBadKey       = errors.New("public key is not a valid P-256 key")
)

var b64 = base64.RawURLEncoding

// Headers is the parsed and syntax-checked set of signing headers.
type Headers struct {
	DeviceID  string // empty on enroll
	Timestamp int64  // Unix seconds
	// TimestampRaw is the header exactly as sent. The canonical string uses
	// this text, not a reformatted number.
	TimestampRaw string
	Nonce        string // base64url, as sent
	Signature    []byte // DER
}

// ParseHeaders reads and validates the signing headers. With requireDevice
// false (enrollment) the device header must be absent.
func ParseHeaders(h http.Header, requireDevice bool) (Headers, error) {
	var out Headers

	device, ok := single(h, HeaderDevice)
	switch {
	case requireDevice:
		if !ok || !ValidDeviceID(device) {
			return out, ErrMalformed
		}
		out.DeviceID = device
	case len(h.Values(HeaderDevice)) != 0:
		return out, ErrMalformed
	}

	ts, ok := single(h, HeaderTimestamp)
	if !ok || len(ts) == 0 || len(ts) > 11 || !allDigits(ts) || (len(ts) > 1 && ts[0] == '0') {
		return out, ErrMalformed
	}
	seconds, err := strconv.ParseInt(ts, 10, 64)
	if err != nil {
		return out, ErrMalformed
	}
	out.Timestamp, out.TimestampRaw = seconds, ts

	nonce, ok := single(h, HeaderNonce)
	if !ok {
		return out, ErrMalformed
	}
	raw, err := b64.Strict().DecodeString(nonce)
	if err != nil || len(raw) != NonceBytes {
		return out, ErrMalformed
	}
	out.Nonce = nonce

	sig, ok := single(h, HeaderSignature)
	if !ok || len(sig) > b64.EncodedLen(maxSignatureBytes) {
		return out, ErrMalformed
	}
	out.Signature, err = b64.Strict().DecodeString(sig)
	if err != nil || len(out.Signature) == 0 || len(out.Signature) > maxSignatureBytes {
		return out, ErrMalformed
	}
	return out, nil
}

// single returns a header that is present exactly once.
func single(h http.Header, name string) (string, bool) {
	values := h.Values(name)
	if len(values) != 1 {
		return "", false
	}
	return values[0], true
}

func allDigits(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			return false
		}
	}
	return true
}

// ValidDeviceID reports whether s has the shape of a device ID: 32 lower-case
// hex characters.
func ValidDeviceID(s string) bool {
	if len(s) != DeviceIDBytes*2 {
		return false
	}
	for i := 0; i < len(s); i++ {
		c := s[i]
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

// Canonical builds the string that is signed. target is the request target
// exactly as sent (path and query). body is the raw request body.
func Canonical(method, target, timestamp, nonce, deviceID string, body []byte) string {
	sum := sha256.Sum256(body)
	return strings.Join([]string{
		Scheme,
		strings.ToUpper(method),
		target,
		timestamp,
		nonce,
		deviceID,
		hex.EncodeToString(sum[:]),
	}, "\n")
}

// CheckTimestamp reports ErrStale when timestamp is more than MaxSkew from now.
func CheckTimestamp(timestamp int64, now time.Time) error {
	diff := now.Unix() - timestamp
	if diff < 0 {
		diff = -diff
	}
	if diff > int64(MaxSkew/time.Second) {
		return ErrStale
	}
	return nil
}

// Verify checks a DER ECDSA P-256 signature over the SHA-256 of canonical.
func Verify(pub *ecdsa.PublicKey, canonical string, signature []byte) error {
	if pub == nil || pub.Curve != elliptic.P256() {
		return ErrBadKey
	}
	digest := sha256.Sum256([]byte(canonical))
	if !ecdsa.VerifyASN1(pub, digest[:], signature) {
		return ErrBadSignature
	}
	return nil
}

// Sign produces the signature header value for canonical. Used by the test
// client and by tests; the phone signs inside the Android Keystore.
func Sign(priv *ecdsa.PrivateKey, canonical string) (string, error) {
	digest := sha256.Sum256([]byte(canonical))
	sig, err := ecdsa.SignASN1(rand.Reader, priv, digest[:])
	if err != nil {
		return "", err
	}
	return b64.EncodeToString(sig), nil
}

// ParsePublicKey decodes a DER SubjectPublicKeyInfo and accepts only an
// ECDSA key on P-256.
func ParsePublicKey(der []byte) (*ecdsa.PublicKey, error) {
	parsed, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return nil, ErrBadKey
	}
	pub, ok := parsed.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		return nil, ErrBadKey
	}
	return pub, nil
}

// NewNonce returns a fresh nonce header value.
func NewNonce() (string, error) {
	return randomB64(NonceBytes)
}

// NewDeviceID returns a fresh random device ID.
func NewDeviceID() (string, error) {
	raw := make([]byte, DeviceIDBytes)
	if _, err := rand.Read(raw); err != nil {
		return "", err
	}
	return hex.EncodeToString(raw), nil
}

// NewToken returns a fresh enrollment token and the hash to store for it.
// Only the hash is ever written to disk.
func NewToken() (token string, hash []byte, err error) {
	token, err = randomB64(TokenBytes)
	if err != nil {
		return "", nil, err
	}
	hash, err = HashToken(token)
	return token, hash, err
}

// HashToken returns the SHA-256 of a token's decoded bytes, or an error if
// the token does not have the right shape.
func HashToken(token string) ([]byte, error) {
	raw, err := b64.Strict().DecodeString(token)
	if err != nil || len(raw) != TokenBytes {
		return nil, fmt.Errorf("token has the wrong shape")
	}
	sum := sha256.Sum256(raw)
	return sum[:], nil
}

func randomB64(n int) (string, error) {
	raw := make([]byte, n)
	if _, err := rand.Read(raw); err != nil {
		return "", err
	}
	return b64.EncodeToString(raw), nil
}
