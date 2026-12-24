package auth

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"net/http"
	"strings"
	"testing"
	"time"
)

func newKey(t *testing.T) *ecdsa.PrivateKey {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return key
}

const (
	goodDevice = "00112233445566778899aabbccddeeff"
	goodNonce  = "AAECAwQFBgcICQoLDA0ODw" // 16 bytes
	goodSig    = "MEUCIQDx"               // syntactically fine; never verified here
)

func headers(pairs ...string) http.Header {
	h := http.Header{}
	for i := 0; i < len(pairs); i += 2 {
		h.Add(pairs[i], pairs[i+1])
	}
	return h
}

func TestCanonicalString(t *testing.T) {
	got := Canonical("post", "/v1/checkin?x=1", "1798000000", goodNonce, goodDevice, []byte(`{"a":1}`))
	want := "HS1\nPOST\n/v1/checkin?x=1\n1798000000\n" + goodNonce + "\n" + goodDevice +
		"\n015abd7f5cc57a2dd94b7590f04ad8084273905ee33ec5cebeae62276a97f862"
	if got != want {
		t.Fatalf("canonical string:\n got %q\nwant %q", got, want)
	}
	if strings.HasSuffix(got, "\n") {
		t.Fatal("canonical string must not end with a line feed")
	}
	// An empty body still contributes its hash, and an empty device ID an empty line.
	enroll := Canonical("POST", "/v1/enroll", "1", goodNonce, "", nil)
	if !strings.HasSuffix(enroll, "\n"+goodNonce+"\n\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855") {
		t.Fatalf("unexpected enroll canonical string: %q", enroll)
	}
}

func TestParseHeadersAccepts(t *testing.T) {
	h, err := ParseHeaders(headers(HeaderDevice, goodDevice, HeaderTimestamp, "1798000000", HeaderNonce, goodNonce, HeaderSignature, goodSig), true)
	if err != nil {
		t.Fatal(err)
	}
	if h.DeviceID != goodDevice || h.Timestamp != 1798000000 || h.TimestampRaw != "1798000000" || h.Nonce != goodNonce || len(h.Signature) == 0 {
		t.Fatalf("unexpected parse result: %+v", h)
	}
	if _, err := ParseHeaders(headers(HeaderTimestamp, "1798000000", HeaderNonce, goodNonce, HeaderSignature, goodSig), false); err != nil {
		t.Fatalf("enroll headers without a device should parse: %v", err)
	}
}

func TestParseHeadersRejects(t *testing.T) {
	base := func() map[string]string {
		return map[string]string{HeaderDevice: goodDevice, HeaderTimestamp: "1798000000", HeaderNonce: goodNonce, HeaderSignature: goodSig}
	}
	cases := map[string]func(m map[string]string){
		"no device":                 func(m map[string]string) { delete(m, HeaderDevice) },
		"device upper case":         func(m map[string]string) { m[HeaderDevice] = strings.ToUpper(goodDevice) },
		"device too short":          func(m map[string]string) { m[HeaderDevice] = goodDevice[:30] },
		"device not hex":            func(m map[string]string) { m[HeaderDevice] = "zz112233445566778899aabbccddeeff" },
		"no timestamp":              func(m map[string]string) { delete(m, HeaderTimestamp) },
		"timestamp negative":        func(m map[string]string) { m[HeaderTimestamp] = "-1798000000" },
		"timestamp with plus":       func(m map[string]string) { m[HeaderTimestamp] = "+1798000000" },
		"timestamp leading zero":    func(m map[string]string) { m[HeaderTimestamp] = "01798000000" },
		"timestamp with space":      func(m map[string]string) { m[HeaderTimestamp] = "1798000000 " },
		"timestamp fractional":      func(m map[string]string) { m[HeaderTimestamp] = "1798000000.5" },
		"timestamp too long":        func(m map[string]string) { m[HeaderTimestamp] = "179800000000" },
		"no nonce":                  func(m map[string]string) { delete(m, HeaderNonce) },
		"nonce too short":           func(m map[string]string) { m[HeaderNonce] = "AAECAwQFBgcICQoLDA0O" },
		"nonce too long":            func(m map[string]string) { m[HeaderNonce] = goodNonce + "AAAA" },
		"nonce padded":              func(m map[string]string) { m[HeaderNonce] = goodNonce + "==" },
		"nonce standard alphabet":   func(m map[string]string) { m[HeaderNonce] = "++ECAwQFBgcICQoLDA0ODw" },
		"nonce non-canonical bits":  func(m map[string]string) { m[HeaderNonce] = "AAECAwQFBgcICQoLDA0ODx" },
		"no signature":              func(m map[string]string) { delete(m, HeaderSignature) },
		"signature empty":           func(m map[string]string) { m[HeaderSignature] = "" },
		"signature not base64url":   func(m map[string]string) { m[HeaderSignature] = "!!!!" },
		"signature longer than DER": func(m map[string]string) { m[HeaderSignature] = strings.Repeat("A", 100) },
	}
	for name, mutate := range cases {
		m := base()
		mutate(m)
		h := http.Header{}
		for k, v := range m {
			h.Set(k, v)
		}
		if _, err := ParseHeaders(h, true); err != ErrMalformed {
			t.Errorf("%s: want ErrMalformed, got %v", name, err)
		}
	}

	// A DER P-256 signature is at most 72 bytes. That length is accepted
	// (it occurs for roughly one signature in four) and one more is not.
	for length, wantErr := range map[int]bool{70: false, 71: false, 72: false, 73: true} {
		m := base()
		m[HeaderSignature] = b64.EncodeToString(bytes.Repeat([]byte{0x30}, length))
		h := http.Header{}
		for k, v := range m {
			h.Set(k, v)
		}
		if _, err := ParseHeaders(h, true); (err != nil) != wantErr {
			t.Errorf("%d-byte signature: err %v, want error %v", length, err, wantErr)
		}
	}

	// A header given twice is refused: which copy would be signed is ambiguous.
	for _, name := range []string{HeaderDevice, HeaderTimestamp, HeaderNonce, HeaderSignature} {
		h := headers(HeaderDevice, goodDevice, HeaderTimestamp, "1798000000", HeaderNonce, goodNonce, HeaderSignature, goodSig)
		h.Add(name, h.Get(name))
		if _, err := ParseHeaders(h, true); err != ErrMalformed {
			t.Errorf("duplicate %s: want ErrMalformed, got %v", name, err)
		}
	}

	// Enrollment must not carry a device header at all.
	h := headers(HeaderDevice, goodDevice, HeaderTimestamp, "1798000000", HeaderNonce, goodNonce, HeaderSignature, goodSig)
	if _, err := ParseHeaders(h, false); err != ErrMalformed {
		t.Errorf("device header on enroll: want ErrMalformed, got %v", err)
	}
}

func TestCheckTimestampWindow(t *testing.T) {
	now := time.Unix(1798000000, 0)
	for offset, wantErr := range map[int64]bool{0: false, 300: false, -300: false, 301: true, -301: true, 86400: true} {
		err := CheckTimestamp(now.Unix()+offset, now)
		if (err != nil) != wantErr {
			t.Errorf("offset %d: error = %v, want error %v", offset, err, wantErr)
		}
	}
}

func TestSignAndVerify(t *testing.T) {
	key, other := newKey(t), newKey(t)
	canonical := Canonical("POST", "/v1/checkin", "1798000000", goodNonce, goodDevice, []byte("body"))
	sigText, err := Sign(key, canonical)
	if err != nil {
		t.Fatal(err)
	}
	sig, err := b64.DecodeString(sigText)
	if err != nil {
		t.Fatal(err)
	}

	if err := Verify(&key.PublicKey, canonical, sig); err != nil {
		t.Fatalf("valid signature refused: %v", err)
	}
	if err := Verify(&other.PublicKey, canonical, sig); err != ErrBadSignature {
		t.Errorf("another key's signature: want ErrBadSignature, got %v", err)
	}
	// Each field of the canonical string is covered by the signature.
	variants := []string{
		Canonical("GET", "/v1/checkin", "1798000000", goodNonce, goodDevice, []byte("body")),
		Canonical("POST", "/v1/enroll", "1798000000", goodNonce, goodDevice, []byte("body")),
		Canonical("POST", "/v1/checkin", "1798000001", goodNonce, goodDevice, []byte("body")),
		Canonical("POST", "/v1/checkin", "1798000000", "AQECAwQFBgcICQoLDA0ODw", goodDevice, []byte("body")),
		Canonical("POST", "/v1/checkin", "1798000000", goodNonce, strings.Repeat("0", 32), []byte("body")),
		Canonical("POST", "/v1/checkin", "1798000000", goodNonce, goodDevice, []byte("bodY")),
	}
	for i, altered := range variants {
		if err := Verify(&key.PublicKey, altered, sig); err != ErrBadSignature {
			t.Errorf("altered field %d: want ErrBadSignature, got %v", i, err)
		}
	}
	for name, bad := range map[string][]byte{"empty": nil, "garbage": []byte("not DER"), "truncated": sig[:len(sig)-1]} {
		if err := Verify(&key.PublicKey, canonical, bad); err != ErrBadSignature {
			t.Errorf("%s signature: want ErrBadSignature, got %v", name, err)
		}
	}
	if err := Verify(nil, canonical, sig); err != ErrBadKey {
		t.Errorf("nil key: want ErrBadKey, got %v", err)
	}
	p384, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	if err := Verify(&p384.PublicKey, canonical, sig); err != ErrBadKey {
		t.Errorf("P-384 key: want ErrBadKey, got %v", err)
	}
}

func TestParsePublicKeyAcceptsOnlyP256(t *testing.T) {
	good, _ := x509.MarshalPKIXPublicKey(&newKey(t).PublicKey)
	if _, err := ParsePublicKey(good); err != nil {
		t.Fatalf("P-256 key refused: %v", err)
	}
	p384, _ := ecdsa.GenerateKey(elliptic.P384(), rand.Reader)
	p384DER, _ := x509.MarshalPKIXPublicKey(&p384.PublicKey)
	rsaKey, _ := rsa.GenerateKey(rand.Reader, 2048)
	rsaDER, _ := x509.MarshalPKIXPublicKey(&rsaKey.PublicKey)
	for name, der := range map[string][]byte{"P-384": p384DER, "RSA": rsaDER, "garbage": []byte("nope"), "empty": nil} {
		if _, err := ParsePublicKey(der); err != ErrBadKey {
			t.Errorf("%s: want ErrBadKey, got %v", name, err)
		}
	}
}

func TestTokens(t *testing.T) {
	token, hash, err := NewToken()
	if err != nil {
		t.Fatal(err)
	}
	again, err := HashToken(token)
	if err != nil || !bytes.Equal(hash, again) {
		t.Fatal("a token must hash to the same value every time")
	}
	other, otherHash, _ := NewToken()
	if other == token || bytes.Equal(hash, otherHash) {
		t.Fatal("two tokens must differ")
	}
	for _, bad := range []string{"", "short", token + "A", token[:len(token)-1] + "=", strings.Repeat("!", 43)} {
		if _, err := HashToken(bad); err == nil {
			t.Errorf("HashToken(%q) should fail", bad)
		}
	}
	id, _ := NewDeviceID()
	if !ValidDeviceID(id) {
		t.Errorf("NewDeviceID produced %q, which ValidDeviceID refuses", id)
	}
	nonce, _ := NewNonce()
	if _, err := ParseHeaders(headers(HeaderTimestamp, "1", HeaderNonce, nonce, HeaderSignature, goodSig), false); err != nil {
		t.Errorf("NewNonce produced a nonce ParseHeaders refuses: %v", err)
	}
}
