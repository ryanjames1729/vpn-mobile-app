// Package alerts holds the alert rules of docs/ARCHITECTURE.md section 6.
//
// It is pure: it is given what the server knew and what just happened, and
// returns the alerts to raise. It reads no clock and no database, so every
// rule can be tested with made-up times. The store calls it inside the
// transaction that records the event, so an alert and its cause are saved
// together or not at all.
package alerts

import (
	"fmt"
	"sort"
	"strings"
	"time"
)

// Rule names, as stored and as sent in the push's tag.
const (
	RulePostureDrop   = "posture_drop"
	RuleRiskyApp      = "risky_app_new"
	RuleMissedCheckin = "missed_checkin"
	RuleDeviceEvent   = "device_event"
	RuleTest          = "test"
)

// Priorities are ntfy's scale: 1 (lowest) to 5 (urgent).
const (
	PriorityLow     = 2
	PriorityDefault = 3
	PriorityHigh    = 4
	PriorityUrgent  = 5
)

// ScoreDrop is how far the score must fall between two reports to alert.
const ScoreDrop = 10

// maxListed bounds how many apps one alert names, so a push stays readable
// and under ntfy's message size.
const maxListed = 10

// Alert is one thing to tell the owner.
type Alert struct {
	Rule     string
	Key      string // what it is about, within the rule: an item ID, a package, ...
	Priority int
	Title    string
	Body     string
	// Open marks a condition that lasts until something ends it (a failing
	// item, a silent device). An open alert is stored unresolved, and is
	// resolved by a later event. Everything else is a one-off note.
	Open bool
}

// Item is one posture check result.
type Item struct {
	ID       string
	State    string // pass, fail or unknown
	Severity string // critical, high, medium or low
}

// App is one app the phone chose to name.
type App struct {
	Package string
	Access  []string
	Source  string
}

// Report is the part of a check-in the rules look at.
type Report struct {
	Score int
	Items []Item
	Apps  []App
}

// Previous is what the server knew about a device before a report arrived.
type Previous struct {
	// First is true when the device has never reported. Its first report
	// sets the baseline and raises no posture or app alert: there is nothing
	// to compare it with, and the owner is looking at the app at that moment.
	First bool
	Score int
	Items map[string]Item     // by item ID
	Apps  map[string][]string // package -> kinds of access already seen
	// OpenPosture holds the item IDs that have an unresolved posture alert.
	OpenPosture map[string]bool
	// Silent is true when a missed-check-in alert is open for the device.
	Silent bool
	// LastHeard is the previous report, or the enrollment if there was none.
	LastHeard time.Time
}

// Resolved names open alerts that an event has ended.
type Resolved struct {
	Rule string
	Key  string
}

// Outcome is what a report leads to.
type Outcome struct {
	Alerts   []Alert
	Resolved []Resolved
}

// Evaluate applies the check-in rules to one report.
func Evaluate(device string, prev Previous, r Report, now time.Time) Outcome {
	var out Outcome

	if prev.Silent {
		out.Resolved = append(out.Resolved, Resolved{Rule: RuleMissedCheckin})
		out.Alerts = append(out.Alerts, Alert{
			Rule:     RuleMissedCheckin,
			Priority: PriorityLow,
			Title:    device + " is back online",
			Body:     fmt.Sprintf("%s checked in again after %s of silence.", device, Span(now.Sub(prev.LastHeard))),
		})
	}
	if prev.First {
		return out
	}

	itemAlerts := 0
	for _, item := range r.Items {
		before, known := prev.Items[item.ID]
		switch {
		case !known:
			// A check this device has not reported before: baseline.
		case item.State == "fail" && before.State != "fail" && failPriority(item.Severity) != 0 && !prev.OpenPosture[item.ID]:
			// (An item that went fail, unknown, fail still has its first
			// alert open; it is not raised a second time.)
			priority := failPriority(item.Severity)
			out.Alerts = append(out.Alerts, Alert{
				Rule:     RulePostureDrop,
				Key:      item.ID,
				Priority: priority,
				Title:    fmt.Sprintf("%s: %s now fails", device, item.ID),
				Body: fmt.Sprintf("The %s check %s went from %s to fail. Score: %d, was %d.",
					item.Severity, item.ID, before.State, r.Score, prev.Score),
				Open: true,
			})
			itemAlerts++
		case item.State == "pass" && prev.OpenPosture[item.ID]:
			out.Resolved = append(out.Resolved, Resolved{Rule: RulePostureDrop, Key: item.ID})
			out.Alerts = append(out.Alerts, Alert{
				Rule:     RulePostureDrop,
				Key:      item.ID,
				Priority: PriorityLow,
				Title:    fmt.Sprintf("%s: %s recovered", device, item.ID),
				Body:     fmt.Sprintf("The check %s passes again. Score: %d.", item.ID, r.Score),
			})
		}
	}
	// A fall in the score with no item alert behind it: checks that do not
	// alert by themselves failed, or checks that passed could no longer be
	// read. When an item alert was raised from this report, it already says
	// the score.
	if itemAlerts == 0 && prev.Score-r.Score >= ScoreDrop {
		out.Alerts = append(out.Alerts, Alert{
			Rule:     RulePostureDrop,
			Key:      "score",
			Priority: PriorityHigh,
			Title:    fmt.Sprintf("%s: score fell from %d to %d", device, prev.Score, r.Score),
			Body:     "No single check went from passing to failing. Checks that used to pass could no longer be read, or minor ones failed. Open the homeshield app to see which.",
		})
	}

	if alert, ok := appAlert(device, prev.Apps, r.Apps); ok {
		out.Alerts = append(out.Alerts, alert)
	}
	return out
}

// failPriority is how loudly an item of this severity is announced when it
// starts to fail, or 0 when it is not announced by itself. A medium item
// (Private DNS, Developer options) moves the score by a few points only, far
// short of ScoreDrop, so without an alert of its own it would fail silently.
func failPriority(severity string) int {
	switch severity {
	case "critical":
		return PriorityUrgent
	case "high":
		return PriorityHigh
	case "medium":
		return PriorityDefault
	}
	return 0
}

// appAlert builds the one alert for every app that is new in this report or
// has gained a kind of access. One alert, however many apps: a phone restore
// that brings fifty apps back must not send fifty pushes.
func appAlert(device string, known map[string][]string, apps []App) (Alert, bool) {
	sorted := append([]App(nil), apps...)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i].Package < sorted[j].Package })

	// A package can be listed twice (once per profile on the phone): the
	// second entry is compared with what the first one already said.
	current := make(map[string][]string, len(known))
	for pkg, access := range known {
		current[pkg] = access
	}
	var lines, packages []string
	for _, app := range sorted {
		before, seen := current[app.Package]
		merged, added := MergeAccess(before, app.Access)
		current[app.Package] = merged
		switch {
		case !seen && len(app.Access) == 0:
			lines = append(lines, fmt.Sprintf("%s (new, from %s)", app.Package, app.Source))
		case !seen:
			lines = append(lines, fmt.Sprintf("%s (new, from %s) has: %s", app.Package, app.Source, strings.Join(added, ", ")))
		case len(added) > 0:
			lines = append(lines, fmt.Sprintf("%s gained: %s", app.Package, strings.Join(added, ", ")))
		default:
			continue
		}
		packages = append(packages, app.Package)
	}
	if len(lines) == 0 {
		return Alert{}, false
	}
	alert := Alert{Rule: RuleRiskyApp, Priority: PriorityHigh}
	if len(lines) == 1 {
		alert.Key = packages[0]
		alert.Title = device + ": an app to review"
	} else {
		alert.Key = fmt.Sprintf("%s+%d", packages[0], len(packages)-1)
		alert.Title = fmt.Sprintf("%s: %d apps to review", device, len(lines))
	}
	if extra := len(lines) - maxListed; extra > 0 {
		lines = append(lines[:maxListed], fmt.Sprintf("and %d more; see the homeshield app.", extra))
	}
	alert.Body = strings.Join(lines, "\n")
	return alert, true
}

// MergeAccess returns the union of two sets of access kinds, sorted, and the
// kinds in seen that known did not hold.
func MergeAccess(known, seen []string) (merged, added []string) {
	have := map[string]bool{}
	for _, kind := range known {
		have[kind] = true
	}
	for _, kind := range seen {
		if !have[kind] {
			have[kind] = true
			added = append(added, kind)
		}
	}
	for kind := range have {
		merged = append(merged, kind)
	}
	sort.Strings(merged)
	sort.Strings(added)
	return merged, added
}

// Missed decides whether a device that has gone quiet is due an alert.
// lastHeard is its last report, or its enrollment if it never reported.
// lastAlert is when the open missed-check-in alert was last raised, or nil.
// The alert repeats every repeat while the silence lasts.
func Missed(device string, reported bool, lastHeard time.Time, lastAlert *time.Time, now time.Time, threshold, repeat time.Duration) (Alert, bool) {
	silence := now.Sub(lastHeard)
	if silence <= threshold {
		return Alert{}, false
	}
	if lastAlert != nil && now.Sub(*lastAlert) < repeat {
		return Alert{}, false
	}
	body := fmt.Sprintf("The last report from %s came at %s.", device, Stamp(lastHeard))
	if !reported {
		body = fmt.Sprintf("%s enrolled at %s and has not reported since.", device, Stamp(lastHeard))
	}
	return Alert{
		Rule:     RuleMissedCheckin,
		Priority: PriorityHigh,
		Title:    fmt.Sprintf("%s: no check-in for %s", device, Span(silence)),
		Body:     body + " If the phone is lost or stolen, follow the lost-phone steps in docs/SETUP.md.",
		Open:     true,
	}, true
}

// Enrolled is the alert for a new device. It is the owner's defence against
// a leaked enrollment link, so it says the name and where it came from.
func Enrolled(name, id, from string, now time.Time) Alert {
	return Alert{
		Rule:     RuleDeviceEvent,
		Key:      "enrolled:" + id,
		Priority: PriorityDefault,
		Title:    "Device enrolled: " + name,
		Body: fmt.Sprintf("A device named %s enrolled from %s at %s. Its ID is %s. If this was not you, revoke it on the server: scripts/admin.sh revoke %s",
			name, from, Stamp(now), id, id),
	}
}

// Revoked is the alert for a device that was revoked.
func Revoked(name, id string) Alert {
	return Alert{
		Rule:     RuleDeviceEvent,
		Key:      "revoked:" + id,
		Priority: PriorityDefault,
		Title:    "Device revoked: " + name,
		Body:     fmt.Sprintf("The device %s (%s) was revoked. Its reports are refused from now on.", name, id),
	}
}

// Test is the alert sent by "admin test-alert", to check that pushes arrive.
func Test(now time.Time) Alert {
	return Alert{
		Rule:     RuleTest,
		Priority: PriorityDefault,
		Title:    "homeshield test alert",
		Body:     "Sent by hand from the server at " + Stamp(now) + ". If you can read this, alerts reach this device.",
	}
}

// Stamp writes a time the way every alert and admin listing does.
func Stamp(t time.Time) string { return t.UTC().Format("2006-01-02 15:04 UTC") }

// Span writes a length of time in the largest unit that fits, rounded down.
func Span(d time.Duration) string {
	unit := func(n int64, name string) string {
		if n == 1 {
			return "1 " + name
		}
		return fmt.Sprintf("%d %ss", n, name)
	}
	switch {
	case d >= 48*time.Hour:
		return unit(int64(d/(24*time.Hour)), "day")
	case d >= 2*time.Hour:
		return unit(int64(d/time.Hour), "hour")
	case d >= 2*time.Minute:
		return unit(int64(d/time.Minute), "minute")
	case d < 0:
		return "0 seconds"
	default:
		return unit(int64(d/time.Second), "second")
	}
}
