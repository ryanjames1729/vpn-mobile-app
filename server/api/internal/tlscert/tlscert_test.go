package tlscert

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"regexp"
	"testing"
	"time"
)

var (
	now = time.Unix(1798000000, 0)
	ip  = net.ParseIP("10.8.0.1")
)

func TestEnsureCreatesTheCertificateOnce(t *testing.T) {
	dir := t.TempDir()
	created, err := Ensure(dir, ip, now)
	if err != nil || !created {
		t.Fatalf("first Ensure: created %v, err %v", created, err)
	}
	pin, err := PinOfFile(dir)
	if err != nil {
		t.Fatal(err)
	}

	data, _ := os.ReadFile(CertPath(dir))
	block, _ := pem.Decode(data)
	cert, err := x509.ParseCertificate(block.Bytes)
	if err != nil {
		t.Fatal(err)
	}
	pub, ok := cert.PublicKey.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		t.Error("certificate key is not EC P-256")
	}
	if len(cert.IPAddresses) != 1 || !cert.IPAddresses[0].Equal(ip) || len(cert.DNSNames) != 0 {
		t.Errorf("subject alternative names: IPs %v, names %v", cert.IPAddresses, cert.DNSNames)
	}
	if years := cert.NotAfter.Sub(now).Hours() / 24 / 365; years < 9.9 || years > 10.1 {
		t.Errorf("valid for %.1f years, want 10", years)
	}
	if cert.IsCA {
		t.Error("the certificate must not be a certificate authority")
	}
	info, _ := os.Stat(KeyPath(dir))
	if info.Mode().Perm() != 0o600 {
		t.Errorf("private key mode is %v, want 0600", info.Mode().Perm())
	}
	if _, err := Load(dir); err != nil {
		t.Errorf("the pair does not load: %v", err)
	}

	// A second start keeps the same key: the phone is pinned to it.
	created, err = Ensure(dir, ip, now.Add(time.Hour))
	if err != nil || created {
		t.Fatalf("second Ensure: created %v, err %v", created, err)
	}
	if again, _ := PinOfFile(dir); again != pin {
		t.Error("the pin changed across a restart")
	}
}

func TestEnsureRefusesHalfAPair(t *testing.T) {
	for _, remove := range []func(string) string{CertPath, KeyPath} {
		dir := t.TempDir()
		if _, err := Ensure(dir, ip, now); err != nil {
			t.Fatal(err)
		}
		os.Remove(remove(dir))
		if created, err := Ensure(dir, ip, now); err == nil || created {
			t.Errorf("with %s missing: created %v, err %v; want an error", remove(dir), created, err)
		}
	}
}

func TestFingerprint(t *testing.T) {
	dir := t.TempDir()
	Ensure(dir, ip, now)
	pin, _ := PinOfFile(dir)
	fp, err := Fingerprint(pin)
	if err != nil || !regexp.MustCompile(`^[0-9A-F]{4}(-[0-9A-F]{4}){3}$`).MatchString(fp) {
		t.Fatalf("fingerprint %q, err %v", fp, err)
	}
	for _, bad := range []string{"", "abc", pin + "A", pin[:len(pin)-1] + "="} {
		if _, err := Fingerprint(bad); err == nil {
			t.Errorf("Fingerprint(%q) should fail", bad)
		}
	}
}

func server(t *testing.T) (url, pin string) {
	t.Helper()
	dir := t.TempDir()
	if _, err := Ensure(dir, net.ParseIP("127.0.0.1"), time.Now()); err != nil {
		t.Fatal(err)
	}
	cert, err := Load(dir)
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.Write([]byte("ok")) }))
	srv.TLS = &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	pin, _ = PinOfFile(dir)
	return srv.URL, pin
}

func get(t *testing.T, url, pin string) error {
	t.Helper()
	cfg, err := ClientConfig(pin)
	if err != nil {
		t.Fatal(err)
	}
	client := &http.Client{Transport: &http.Transport{TLSClientConfig: cfg}, Timeout: 5 * time.Second}
	resp, err := client.Get(url)
	if err == nil {
		resp.Body.Close()
	}
	return err
}

func TestPinnedClientAcceptsOnlyItsServer(t *testing.T) {
	urlA, pinA := server(t)
	urlB, pinB := server(t)
	if pinA == pinB {
		t.Fatal("two servers got the same key")
	}
	if err := get(t, urlA, pinA); err != nil {
		t.Errorf("the right pin was refused: %v", err)
	}
	if err := get(t, urlB, pinA); err == nil {
		t.Error("a server with a different key was accepted")
	}
	if err := get(t, urlA, pinB); err == nil {
		t.Error("the wrong pin was accepted")
	}
	if _, err := ClientConfig("not-a-pin"); err == nil {
		t.Error("a malformed pin must be refused, not treated as \"accept anything\"")
	}
}
