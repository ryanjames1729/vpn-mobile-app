package auth

import (
	"crypto/x509"
	"encoding/json"
	"flag"
	"os"
	"path/filepath"
	"testing"
)

// The vectors file is shared with the Android client, which must build the
// same canonical strings and accept and refuse the same signatures.
//
// Regenerate (only when the scheme changes, which also means a new scheme
// version) with:  go test ./internal/auth -run TestSigningVectors -update
var update = flag.Bool("update", false, "rewrite testdata/signing-vectors.json with a fresh throwaway key")

var vectorsPath = filepath.Join("..", "..", "..", "..", "testdata", "signing-vectors.json")

type vectorFile struct {
	Description string   `json:"description"`
	Scheme      string   `json:"scheme"`
	PublicKey   string   `json:"public_key"`
	Vectors     []vector `json:"vectors"`
}

type vector struct {
	Name      string `json:"name"`
	Method    string `json:"method"`
	Target    string `json:"target"`
	Timestamp string `json:"timestamp"`
	Nonce     string `json:"nonce"`
	DeviceID  string `json:"device_id"`
	Body      string `json:"body_base64url"`
	Canonical string `json:"canonical"`
	Signature string `json:"signature"`
	Valid     bool   `json:"valid"`
}

func TestSigningVectors(t *testing.T) {
	if *update {
		writeVectors(t)
	}
	data, err := os.ReadFile(vectorsPath)
	if err != nil {
		t.Fatal(err)
	}
	var file vectorFile
	if err := json.Unmarshal(data, &file); err != nil {
		t.Fatal(err)
	}
	if file.Scheme != Scheme {
		t.Fatalf("vectors are for scheme %q, this code implements %q", file.Scheme, Scheme)
	}
	keyDER, err := b64.DecodeString(file.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	pub, err := ParsePublicKey(keyDER)
	if err != nil {
		t.Fatal(err)
	}
	if len(file.Vectors) < 8 {
		t.Fatalf("only %d vectors; the file looks truncated", len(file.Vectors))
	}
	valid, invalid := 0, 0
	for _, v := range file.Vectors {
		body, err := b64.DecodeString(v.Body)
		if err != nil {
			t.Fatalf("%s: body: %v", v.Name, err)
		}
		if got := Canonical(v.Method, v.Target, v.Timestamp, v.Nonce, v.DeviceID, body); got != v.Canonical {
			t.Errorf("%s: canonical string\n got %q\nwant %q", v.Name, got, v.Canonical)
		}
		sig, err := b64.DecodeString(v.Signature)
		if err != nil {
			t.Fatalf("%s: signature: %v", v.Name, err)
		}
		err = Verify(pub, v.Canonical, sig)
		if v.Valid {
			valid++
		} else {
			invalid++
		}
		if (err == nil) != v.Valid {
			t.Errorf("%s: verify error = %v, but valid = %v", v.Name, err, v.Valid)
		}
	}
	if valid == 0 || invalid == 0 {
		t.Fatalf("need both valid and invalid vectors, have %d and %d", valid, invalid)
	}
}

func writeVectors(t *testing.T) {
	key, other := newKey(t), newKey(t)
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		t.Fatal(err)
	}
	const device = "5d2b6c1e0f9a48d3b7c4e1a2f3b4c5d6"
	report := []byte(`{"schema":1,"sent_at":1798000000,"app_version":"0.1.0","android":{"sdk":37,"security_patch":"2026-12-05"},"posture":{"score":86,"items":[{"id":"usb_debugging","state":"fail","severity":"high"}]},"apps":{"total":142,"risky":[]}}`)

	make1 := func(name, method, target, timestamp, nonce, deviceID string, body []byte) vector {
		canonical := Canonical(method, target, timestamp, nonce, deviceID, body)
		sig, err := Sign(key, canonical)
		if err != nil {
			t.Fatal(err)
		}
		return vector{name, method, target, timestamp, nonce, deviceID, b64.EncodeToString(body), canonical, sig, true}
	}
	checkin := make1("check-in", "POST", "/v1/checkin", "1798000000", "AAECAwQFBgcICQoLDA0ODw", device, report)
	vectors := []vector{
		checkin,
		make1("enroll: the device ID line is empty", "POST", "/v1/enroll", "1798000001", "EBESExQVFhcYGRobHB0eHw", "",
			[]byte(`{"token":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","public_key":"AA","attestation":[]}`)),
		make1("empty body", "POST", "/v1/checkin", "1798000002", "ICEiIyQlJicoKSorLC0uLw", device, nil),
		make1("method given in lower case is signed in upper case", "post", "/v1/checkin", "1798000003", "MDEyMzQ1Njc4OTo7PD0-Pw", device, report),
		make1("the query string is part of what is signed, exactly as sent", "POST", "/v1/checkin?a=1&b=%20x", "1798000004", "QEFCQ0RFRkdISUpLTE1OTw", device, report),
		make1("body with characters outside ASCII is hashed as its UTF-8 bytes", "POST", "/v1/checkin", "1798000005", "UFFSU1RVVldYWVpbXF1eXw", device,
			[]byte("{\"note\":\"caf\u00e9 \u2713\"}")),
		make1("body bytes are hashed as sent: this one has a trailing line feed", "POST", "/v1/checkin", "1798000006", "YGFiY2RlZmdoaWprbG1ubw", device,
			append(append([]byte{}, report...), '\n')),
	}

	// Invalid: the signature of the first vector, presented for a different body.
	alteredBody := []byte(`{"schema":1,"posture":{"score":100}}`)
	vectors = append(vectors, vector{
		"refused: signature made over a different body", "POST", "/v1/checkin", checkin.Timestamp, checkin.Nonce, device,
		b64.EncodeToString(alteredBody), Canonical("POST", "/v1/checkin", checkin.Timestamp, checkin.Nonce, device, alteredBody), checkin.Signature, false,
	})
	// Invalid: the right canonical string, signed by a key that is not the device's.
	foreign, err := Sign(other, checkin.Canonical)
	if err != nil {
		t.Fatal(err)
	}
	wrongKey := checkin
	wrongKey.Name, wrongKey.Signature, wrongKey.Valid = "refused: signed by a different key", foreign, false
	vectors = append(vectors, wrongKey)
	// Invalid: the signature of the first vector, presented with another timestamp.
	vectors = append(vectors, vector{
		"refused: signature made for a different timestamp", "POST", "/v1/checkin", "1798000300", checkin.Nonce, device,
		checkin.Body, Canonical("POST", "/v1/checkin", "1798000300", checkin.Nonce, device, report), checkin.Signature, false,
	})

	file := vectorFile{
		Description: "Test vectors for homeshield request signing, scheme HS1 (docs/ARCHITECTURE.md section 4). " +
			"For each vector: build the canonical string from the fields and compare it with \"canonical\"; then verify " +
			"\"signature\" (ECDSA P-256 with SHA-256, DER, base64url without padding) over the canonical string with " +
			"\"public_key\" (DER SubjectPublicKeyInfo, base64url) and compare the outcome with \"valid\". " +
			"ECDSA signatures differ on every run, so an implementation is checked by verifying these, not by reproducing them. " +
			"The private key that made them was discarded. Generated by server/api/internal/auth/vectors_test.go.",
		Scheme:    Scheme,
		PublicKey: b64.EncodeToString(pubDER),
		Vectors:   vectors,
	}
	data, err := json.MarshalIndent(file, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(filepath.Dir(vectorsPath), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(vectorsPath, append(data, '\n'), 0o644); err != nil {
		t.Fatal(err)
	}
}
