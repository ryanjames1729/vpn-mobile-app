// Command hsctl is a test client for the homeshield API. It does what the
// Android app does (enroll, then send signed check-ins over pinned TLS), but
// with a software key kept in a file, so the server can be tested end to end
// without a phone. It is used by the integration tests. It is not part of
// the deployed server and must not be used to enroll a real device: a key in
// a file has none of the protection of the phone's hardware keystore.
//
//	hsctl health  -state DIR
//	hsctl enroll  -state DIR -link 'homeshield://enroll?...'
//	hsctl checkin -state DIR [-score N] [-items LIST] [-risky LIST] [-replay] [-skew SECONDS] [-tamper]
//
// -items is a comma-separated list of id=state:severity, for example
// "screen_lock=fail:critical,usb_debugging=pass:high". -risky is a
// comma-separated list of package=kind+kind, for example
// "com.example.app=accessibility+overlay".
package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/tlscert"
)

type state struct {
	URL      string `json:"url"`
	Pin      string `json:"pin"`
	DeviceID string `json:"device_id"`
}

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	flags := flag.NewFlagSet(os.Args[1], flag.ExitOnError)
	dir := flags.String("state", "", "directory holding this test device's key and server details")
	link := flags.String("link", "", "enrollment link (enroll only)")
	score := flags.Int("score", 100, "posture score to report (checkin only)")
	items := flags.String("items", "", "posture items to report, as id=state:severity,... (checkin only)")
	risky := flags.String("risky", "", "apps to report, as package=kind+kind,... (checkin only)")
	replay := flags.Bool("replay", false, "send the same signed request twice; succeeds if the second is refused")
	skew := flags.Int("skew", 0, "shift the timestamp by this many seconds")
	tamper := flags.Bool("tamper", false, "change the body after signing; succeeds if the request is refused")
	flags.Parse(os.Args[2:])
	if *dir == "" {
		usage()
	}

	var err error
	switch os.Args[1] {
	case "health":
		err = health(*dir)
	case "enroll":
		err = enroll(*dir, *link)
	case "checkin":
		err = checkin(*dir, *score, *items, *risky, *skew, *replay, *tamper)
	default:
		usage()
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "hsctl:", err)
		os.Exit(1)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: hsctl health|enroll|checkin -state DIR [options]   (a test client; see the source)")
	os.Exit(2)
}

func client(pin string) (*http.Client, error) {
	tlsConfig, err := tlscert.ClientConfig(pin)
	if err != nil {
		return nil, err
	}
	return &http.Client{Timeout: 10 * time.Second, Transport: &http.Transport{TLSClientConfig: tlsConfig}}, nil
}

func loadState(dir string) (state, *ecdsa.PrivateKey, error) {
	var s state
	data, err := os.ReadFile(filepath.Join(dir, "device.json"))
	if err != nil {
		return s, nil, fmt.Errorf("not enrolled yet: %w", err)
	}
	if err := json.Unmarshal(data, &s); err != nil {
		return s, nil, err
	}
	keyPEM, err := os.ReadFile(filepath.Join(dir, "key.pem"))
	if err != nil {
		return s, nil, err
	}
	block, _ := pem.Decode(keyPEM)
	if block == nil {
		return s, nil, errors.New("key.pem is not PEM")
	}
	parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return s, nil, err
	}
	key, ok := parsed.(*ecdsa.PrivateKey)
	if !ok {
		return s, nil, errors.New("key.pem is not an EC key")
	}
	return s, key, nil
}

func health(dir string) error {
	s, _, err := loadState(dir)
	if err != nil {
		return err
	}
	c, err := client(s.Pin)
	if err != nil {
		return err
	}
	resp, err := c.Get(s.URL + "/healthz")
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1024))
	fmt.Printf("%d %s", resp.StatusCode, body)
	if resp.StatusCode != http.StatusOK {
		return errors.New("not healthy")
	}
	return nil
}

func enroll(dir, link string) error {
	u, err := url.Parse(link)
	if err != nil || u.Scheme != "homeshield" || u.Host != "enroll" {
		return errors.New("that is not a homeshield enrollment link")
	}
	q := u.Query()
	s := state{URL: q.Get("u"), Pin: q.Get("p")}
	token := q.Get("t")
	if s.URL == "" || s.Pin == "" || token == "" {
		return errors.New("the enrollment link is incomplete")
	}

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return err
	}
	pubDER, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		return err
	}
	body, err := json.Marshal(map[string]any{
		"token":       token,
		"public_key":  base64.RawURLEncoding.EncodeToString(pubDER),
		"attestation": []string{}, // a software key has nothing to attest
	})
	if err != nil {
		return err
	}
	status, reply, err := send(s, key, "", "/v1/enroll", body)
	if err != nil {
		return err
	}
	fmt.Printf("%d %s", status, reply)
	if status != http.StatusOK {
		return errors.New("enrollment refused")
	}
	var answer struct {
		DeviceID string `json:"device_id"`
	}
	if err := json.Unmarshal(reply, &answer); err != nil || !auth.ValidDeviceID(answer.DeviceID) {
		return errors.New("the server's answer holds no device ID")
	}
	s.DeviceID = answer.DeviceID

	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	keyDER, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return err
	}
	if err := os.WriteFile(filepath.Join(dir, "key.pem"), pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER}), 0o600); err != nil {
		return err
	}
	stateJSON, _ := json.MarshalIndent(s, "", "  ")
	return os.WriteFile(filepath.Join(dir, "device.json"), stateJSON, 0o600)
}

// parseItems reads "id=state:severity,...".
func parseItems(list string) ([]map[string]string, error) {
	out := []map[string]string{}
	for _, entry := range strings.Split(list, ",") {
		id, rest, ok := strings.Cut(entry, "=")
		state, severity, ok2 := strings.Cut(rest, ":")
		if !ok || !ok2 {
			return nil, fmt.Errorf("-items entry %q is not id=state:severity", entry)
		}
		out = append(out, map[string]string{"id": id, "state": state, "severity": severity})
	}
	return out, nil
}

// parseRisky reads "package=kind+kind,...". An entry without "=" is an app
// with no special access.
func parseRisky(list string) []map[string]any {
	out := []map[string]any{}
	if list == "" {
		return out
	}
	for _, entry := range strings.Split(list, ",") {
		pkg, kinds, _ := strings.Cut(entry, "=")
		app := map[string]any{"package": pkg, "access": []string{}, "source": "sideload"}
		if kinds != "" {
			app["access"] = strings.Split(kinds, "+")
			app["access_basis"] = "granted"
		}
		out = append(out, app)
	}
	return out
}

func checkin(dir string, score int, itemList, riskyList string, skew int, replay, tamper bool) error {
	s, key, err := loadState(dir)
	if err != nil {
		return err
	}
	state := "pass"
	if score < 100 {
		state = "fail"
	}
	items := []map[string]string{{"id": "usb_debugging", "state": state, "severity": "high"}}
	if itemList != "" {
		if items, err = parseItems(itemList); err != nil {
			return err
		}
	}
	body, err := json.Marshal(map[string]any{
		"schema":      1,
		"sent_at":     time.Now().Unix(),
		"app_version": "0.0.0-hsctl",
		"android":     map[string]any{"sdk": 37, "security_patch": "2026-12-05"},
		"posture":     map[string]any{"score": score, "items": items},
		"apps":        map[string]any{"total": 1, "risky": parseRisky(riskyList)},
	})
	if err != nil {
		return err
	}
	sent := body
	if tamper {
		sent = bytes.Replace(body, []byte(`"total":1`), []byte(`"total":2`), 1)
	}
	req, err := build(s, key, s.DeviceID, "/v1/checkin", body, skew)
	if err != nil {
		return err
	}
	c, err := client(s.Pin)
	if err != nil {
		return err
	}
	first, reply, err := do(c, req, sent)
	if err != nil {
		return err
	}
	fmt.Printf("%d %s", first, reply)

	switch {
	case replay:
		second, reply, err := do(c, req, sent)
		if err != nil {
			return err
		}
		fmt.Printf("%d %s", second, reply)
		if first != http.StatusOK || second != http.StatusUnauthorized {
			return errors.New("expected the first request accepted and its replay refused")
		}
	case tamper || skew != 0:
		if first != http.StatusUnauthorized {
			return errors.New("expected the request to be refused")
		}
	case first != http.StatusOK:
		return errors.New("check-in refused")
	}
	return nil
}

// build signs signedBody and prepares the request headers. The body that is
// actually sent is given to do; the two differ only when a test wants a body
// that does not match its signature.
func build(s state, key *ecdsa.PrivateKey, deviceID, path string, signedBody []byte, skew int) (*http.Request, error) {
	timestamp := strconv.FormatInt(time.Now().Unix()+int64(skew), 10)
	nonce, err := auth.NewNonce()
	if err != nil {
		return nil, err
	}
	signature, err := auth.Sign(key, auth.Canonical(http.MethodPost, path, timestamp, nonce, deviceID, signedBody))
	if err != nil {
		return nil, err
	}
	req, err := http.NewRequest(http.MethodPost, s.URL+path, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/json")
	if deviceID != "" {
		req.Header.Set(auth.HeaderDevice, deviceID)
	}
	req.Header.Set(auth.HeaderTimestamp, timestamp)
	req.Header.Set(auth.HeaderNonce, nonce)
	req.Header.Set(auth.HeaderSignature, signature)
	return req, nil
}

func do(c *http.Client, req *http.Request, body []byte) (int, []byte, error) {
	attempt := req.Clone(req.Context())
	attempt.Body = io.NopCloser(bytes.NewReader(body))
	attempt.ContentLength = int64(len(body))
	resp, err := c.Do(attempt)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	reply, err := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	return resp.StatusCode, reply, err
}

func send(s state, key *ecdsa.PrivateKey, deviceID, path string, body []byte) (int, []byte, error) {
	req, err := build(s, key, deviceID, path, body, 0)
	if err != nil {
		return 0, nil, err
	}
	c, err := client(s.Pin)
	if err != nil {
		return 0, nil, err
	}
	return do(c, req, body)
}
