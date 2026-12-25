package auth

import (
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"testing"
)

// The header cases are shared with the Android client: its tests hold the
// headers it produces to the same verdicts (docs/ARCHITECTURE.md section 4).
func TestHeaderCases(t *testing.T) {
	data, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "testdata", "header-cases.json"))
	if err != nil {
		t.Fatal(err)
	}
	var file struct {
		Scheme string `json:"scheme"`
		Cases  []struct {
			Name          string              `json:"name"`
			RequireDevice bool                `json:"require_device"`
			Headers       map[string][]string `json:"headers"`
			Valid         bool                `json:"valid"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(data, &file); err != nil {
		t.Fatal(err)
	}
	if file.Scheme != Scheme {
		t.Fatalf("cases are for scheme %q, this code implements %q", file.Scheme, Scheme)
	}
	if len(file.Cases) < 30 {
		t.Fatalf("only %d cases; the file looks truncated", len(file.Cases))
	}
	valid, invalid := 0, 0
	for _, c := range file.Cases {
		h := http.Header{}
		for name, values := range c.Headers {
			for _, v := range values {
				h.Add(name, v)
			}
		}
		_, err := ParseHeaders(h, c.RequireDevice)
		if (err == nil) != c.Valid {
			t.Errorf("%s: parse error = %v, but valid = %v", c.Name, err, c.Valid)
		}
		if c.Valid {
			valid++
		} else {
			invalid++
		}
	}
	if valid == 0 || invalid == 0 {
		t.Fatalf("need both valid and invalid cases, have %d and %d", valid, invalid)
	}
}
