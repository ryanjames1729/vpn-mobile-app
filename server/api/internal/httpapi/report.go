package httpapi

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
)

// Report is the check-in payload, docs/ARCHITECTURE.md section 5.1. Only the
// fields the server acts on are declared; the stored copy is the request body
// as it was signed.
type Report struct {
	Schema     int    `json:"schema"`
	SentAt     int64  `json:"sent_at"`
	AppVersion string `json:"app_version"`
	Posture    struct {
		Score *int          `json:"score"`
		Items []PostureItem `json:"items"`
	} `json:"posture"`
	Apps struct {
		Total int        `json:"total"`
		Risky []RiskyApp `json:"risky"`
	} `json:"apps"`
}

// PostureItem is one posture check result.
type PostureItem struct {
	ID       string `json:"id"`
	State    string `json:"state"`
	Severity string `json:"severity"`
}

// RiskyApp is an app the phone chose to name: high-risk access or sideloaded.
type RiskyApp struct {
	Package     string   `json:"package"`
	Access      []string `json:"access"`
	AccessBasis string   `json:"access_basis"`
	Source      string   `json:"source"`
}

const (
	maxPostureItems = 100
	maxRiskyApps    = 1000
	maxAccessKinds  = 20
)

var (
	identRe   = regexp.MustCompile(`^[a-z0-9_]{1,64}$`)
	packageRe = regexp.MustCompile(`^[A-Za-z0-9._]{1,255}$`)
	versionRe = regexp.MustCompile(`^[A-Za-z0-9._+-]{1,64}$`)

	states     = map[string]bool{"pass": true, "fail": true, "unknown": true}
	severities = map[string]bool{"critical": true, "high": true, "medium": true, "low": true}
	bases      = map[string]bool{"granted": true, "requested": true}
)

// ParseReport decodes and validates a check-in body. The error text is safe
// to return to the (already authenticated) client.
func ParseReport(body []byte) (Report, error) {
	var r Report
	dec := json.NewDecoder(bytes.NewReader(body))
	if err := dec.Decode(&r); err != nil {
		return r, errors.New("body is not valid JSON of the expected shape")
	}
	if dec.More() {
		return r, errors.New("body holds more than one JSON value")
	}
	if r.Schema != 1 {
		return r, fmt.Errorf("schema %d is not supported", r.Schema)
	}
	if !versionRe.MatchString(r.AppVersion) {
		return r, errors.New("app_version is missing or malformed")
	}
	if r.Posture.Score == nil || *r.Posture.Score < 0 || *r.Posture.Score > 100 {
		return r, errors.New("posture.score must be between 0 and 100")
	}
	if len(r.Posture.Items) > maxPostureItems {
		return r, errors.New("too many posture items")
	}
	seen := map[string]bool{}
	for _, item := range r.Posture.Items {
		if !identRe.MatchString(item.ID) || !states[item.State] || !severities[item.Severity] {
			return r, errors.New("a posture item is malformed")
		}
		if seen[item.ID] {
			return r, errors.New("a posture item appears twice")
		}
		seen[item.ID] = true
	}
	if r.Apps.Total < 0 || r.Apps.Total > 100000 {
		return r, errors.New("apps.total is out of range")
	}
	if len(r.Apps.Risky) > maxRiskyApps {
		return r, errors.New("too many apps listed")
	}
	for _, app := range r.Apps.Risky {
		if !packageRe.MatchString(app.Package) || !identRe.MatchString(app.Source) || len(app.Access) > maxAccessKinds {
			return r, errors.New("an app entry is malformed")
		}
		if len(app.Access) > 0 && !bases[app.AccessBasis] {
			return r, errors.New("an app entry is malformed")
		}
		for _, kind := range app.Access {
			if !identRe.MatchString(kind) {
				return r, errors.New("an app entry is malformed")
			}
		}
	}
	return r, nil
}

// ForAlerts returns the part of a validated report the alert rules look at.
func (r Report) ForAlerts() alerts.Report {
	out := alerts.Report{Score: *r.Posture.Score}
	for _, item := range r.Posture.Items {
		out.Items = append(out.Items, alerts.Item{ID: item.ID, State: item.State, Severity: item.Severity})
	}
	for _, app := range r.Apps.Risky {
		out.Apps = append(out.Apps, alerts.App{Package: app.Package, Access: app.Access, Source: app.Source})
	}
	return out
}
