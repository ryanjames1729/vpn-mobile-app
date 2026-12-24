// Package tlscert creates and loads the server's self-signed certificate and
// computes its pin. See docs/ARCHITECTURE.md section 2.5.
package tlscert

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/pem"
	"errors"
	"fmt"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	certFile = "server.crt"
	keyFile  = "server.key"
	// Lifetime of the certificate. Replacing it means re-enrolling the phone.
	lifetime = 10 * 365 * 24 * time.Hour
)

// CertPath and KeyPath are where the files live inside dir.
func CertPath(dir string) string { return filepath.Join(dir, certFile) }
func KeyPath(dir string) string  { return filepath.Join(dir, keyFile) }

// Ensure creates the certificate and key in dir if neither exists, and
// reports whether it created them. A half-present pair is an error: it is
// never silently replaced, because the phone is pinned to the old key.
func Ensure(dir string, ip net.IP, now time.Time) (created bool, err error) {
	_, certErr := os.Stat(CertPath(dir))
	_, keyErr := os.Stat(KeyPath(dir))
	switch {
	case certErr == nil && keyErr == nil:
		return false, nil
	case errors.Is(certErr, os.ErrNotExist) && errors.Is(keyErr, os.ErrNotExist):
	default:
		return false, fmt.Errorf("%s holds only part of a certificate and key pair; restore the missing file or remove both (removing them means re-enrolling the phone)", dir)
	}

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return false, err
	}
	serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 127))
	if err != nil {
		return false, err
	}
	template := &x509.Certificate{
		SerialNumber:          serial,
		Subject:               pkix.Name{CommonName: "homeshield"},
		NotBefore:             now.Add(-time.Hour),
		NotAfter:              now.Add(lifetime),
		KeyUsage:              x509.KeyUsageDigitalSignature,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		BasicConstraintsValid: true,
		IPAddresses:           []net.IP{ip},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		return false, err
	}
	keyDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return false, err
	}
	// Key first, then certificate, so that a crash between the two leaves a
	// state Ensure refuses rather than a certificate without its key.
	if err := writeNew(KeyPath(dir), pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER}), 0o600); err != nil {
		return false, err
	}
	if err := writeNew(CertPath(dir), pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o644); err != nil {
		return false, err
	}
	return true, nil
}

func writeNew(path string, data []byte, mode os.FileMode) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, mode)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

// Load reads the pair for use by the HTTPS server.
func Load(dir string) (tls.Certificate, error) {
	return tls.LoadX509KeyPair(CertPath(dir), KeyPath(dir))
}

// PinOfFile returns the pin of the certificate stored in dir.
func PinOfFile(dir string) (string, error) {
	data, err := os.ReadFile(CertPath(dir))
	if err != nil {
		return "", err
	}
	block, _ := pem.Decode(data)
	if block == nil || block.Type != "CERTIFICATE" {
		return "", fmt.Errorf("%s is not a PEM certificate", CertPath(dir))
	}
	cert, err := x509.ParseCertificate(block.Bytes)
	if err != nil {
		return "", err
	}
	return Pin(cert), nil
}

// Pin is the base64url SHA-256 of the certificate's public key
// (SubjectPublicKeyInfo). It is not secret.
func Pin(cert *x509.Certificate) string {
	sum := sha256.Sum256(cert.RawSubjectPublicKeyInfo)
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// Fingerprint is the short form of a pin that a person compares by eye:
// the first 8 bytes of the hash as four groups of hex.
func Fingerprint(pin string) (string, error) {
	raw, err := base64.RawURLEncoding.Strict().DecodeString(pin)
	if err != nil || len(raw) != sha256.Size {
		return "", fmt.Errorf("not a pin")
	}
	h := strings.ToUpper(hex.EncodeToString(raw[:8]))
	return h[0:4] + "-" + h[4:8] + "-" + h[8:12] + "-" + h[12:16], nil
}

// ClientConfig returns a TLS configuration that accepts exactly one server:
// the one whose public key matches pin. Certificate authorities, names and
// dates are not consulted; the pin is the whole of the trust decision, as in
// the Android app.
func ClientConfig(pin string) (*tls.Config, error) {
	if _, err := Fingerprint(pin); err != nil {
		return nil, err
	}
	return &tls.Config{
		MinVersion: tls.VersionTLS13,
		// Verification is done by VerifyConnection below instead of the
		// default chain building, which cannot express "this key only".
		InsecureSkipVerify: true, //nolint:gosec // replaced by the pin check
		VerifyConnection: func(state tls.ConnectionState) error {
			if len(state.PeerCertificates) == 0 {
				return errors.New("server sent no certificate")
			}
			if Pin(state.PeerCertificates[0]) != pin {
				return errors.New("server certificate does not match the pin")
			}
			return nil
		},
	}, nil
}

// CertSHA256 returns the SHA-256 of the whole certificate, as colon-separated
// hex. This is the fingerprint other programs show when asked to trust a
// self-signed certificate (the ntfy app, a browser), so the owner can
// compare. It is not the pin, which covers the public key only.
func CertSHA256(dir string) (string, error) {
	data, err := os.ReadFile(CertPath(dir))
	if err != nil {
		return "", err
	}
	block, _ := pem.Decode(data)
	if block == nil || block.Type != "CERTIFICATE" {
		return "", errors.New("the certificate file is not PEM")
	}
	sum := sha256.Sum256(block.Bytes)
	parts := make([]string, len(sum))
	for i, b := range sum {
		parts[i] = fmt.Sprintf("%02X", b)
	}
	return strings.Join(parts, ":"), nil
}
