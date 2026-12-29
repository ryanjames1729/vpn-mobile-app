package alerts

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

var now = time.Unix(1798000000, 0).UTC()

// known is a previous state with one report behind it.
func known(score int, items ...Item) Previous {
	prev := Previous{Score: score, Items: map[string]Item{}, Apps: map[string][]string{}, OpenPosture: map[string]bool{}, LastHeard: now.Add(-time.Hour)}
	for _, item := range items {
		prev.Items[item.ID] = item
	}
	return prev
}

func TestFirstReportOnlySetsTheBaseline(t *testing.T) {
	prev := known(0)
	prev.First = true
	out := Evaluate("pixel", prev, Report{
		Score: 20,
		Items: []Item{{"screen_lock", "fail", "critical"}},
		Apps:  []App{{Package: "com.x", Access: []string{"accessibility"}, Source: "sideload"}},
	}, now)
	if len(out.Alerts) != 0 || len(out.Resolved) != 0 {
		t.Fatalf("a first report must raise nothing: %+v", out)
	}
}

func TestItemTransitions(t *testing.T) {
	cases := []struct {
		before, after, severity string
		open                    bool
		wantPriority            int  // 0: no alert
		wantResolved            bool // a "recovered" note that closes the open alert
	}{
		{"pass", "fail", "critical", false, PriorityUrgent, false},
		{"pass", "fail", "high", false, PriorityHigh, false},
		{"pass", "fail", "medium", false, PriorityDefault, false},
		{"unknown", "fail", "medium", false, PriorityDefault, false},
		{"unknown", "fail", "medium", true, 0, false},
		{"fail", "pass", "medium", true, PriorityLow, true},
		{"pass", "fail", "low", false, 0, false},
		{"pass", "fail", "", false, 0, false},
		{"unknown", "fail", "high", false, PriorityHigh, false},
		{"unknown", "fail", "high", true, 0, false}, // fail, unknown, fail: already open
		{"fail", "fail", "critical", true, 0, false},
		{"fail", "fail", "critical", false, 0, false},
		{"pass", "pass", "critical", false, 0, false},
		{"pass", "unknown", "critical", false, 0, false},
		{"fail", "unknown", "critical", true, 0, false},
		{"fail", "pass", "critical", true, PriorityLow, true},
		{"unknown", "pass", "critical", true, PriorityLow, true},
		{"fail", "pass", "critical", false, 0, false}, // failed at baseline: nothing was raised, nothing to end
	}
	for _, c := range cases {
		name := fmt.Sprintf("%s to %s (%s, open=%v)", c.before, c.after, c.severity, c.open)
		prev := known(80, Item{"lock", c.before, c.severity})
		prev.OpenPosture["lock"] = c.open
		// The score does not move, so only the item rule can fire.
		out := Evaluate("pixel", prev, Report{Score: 80, Items: []Item{{"lock", c.after, c.severity}}}, now)

		if c.wantPriority == 0 {
			if len(out.Alerts) != 0 || len(out.Resolved) != 0 {
				t.Errorf("%s: want nothing, got %+v", name, out)
			}
			continue
		}
		if len(out.Alerts) != 1 {
			t.Errorf("%s: want one alert, got %+v", name, out.Alerts)
			continue
		}
		a := out.Alerts[0]
		if a.Rule != RulePostureDrop || a.Key != "lock" || a.Priority != c.wantPriority || !strings.Contains(a.Title, "pixel") || !strings.Contains(a.Title, "lock") {
			t.Errorf("%s: alert %+v", name, a)
		}
		if c.wantResolved {
			if a.Open || len(out.Resolved) != 1 || out.Resolved[0] != (Resolved{RulePostureDrop, "lock"}) {
				t.Errorf("%s: want a closing note, got %+v", name, out)
			}
		} else if !a.Open || len(out.Resolved) != 0 {
			t.Errorf("%s: want an open alert and nothing resolved, got %+v", name, out)
		}
	}
}

func TestANewCheckIsABaselineNotAnAlert(t *testing.T) {
	// An app update adds a check the server has not seen. It fails.
	out := Evaluate("pixel", known(80, Item{"lock", "pass", "critical"}),
		Report{Score: 80, Items: []Item{{"lock", "pass", "critical"}, {"new_check", "fail", "critical"}}}, now)
	if len(out.Alerts) != 0 {
		t.Fatalf("got %+v", out.Alerts)
	}
}

func TestScoreDrop(t *testing.T) {
	// A low item raises no alert of its own, so only the score rule can fire.
	minor := func(state string) []Item { return []Item{{"backup", state, "low"}} }
	for _, c := range []struct {
		before, after int
		want          bool
	}{
		{90, 81, false},
		{90, 80, true},
		{90, 50, true},
		{80, 90, false},
		{80, 80, false},
	} {
		out := Evaluate("pixel", known(c.before, minor("pass")...), Report{Score: c.after, Items: minor("fail")}, now)
		if got := len(out.Alerts) == 1; got != c.want {
			t.Errorf("%d to %d: alerts %+v, want one: %v", c.before, c.after, out.Alerts, c.want)
			continue
		}
		if c.want {
			a := out.Alerts[0]
			if a.Rule != RulePostureDrop || a.Key != "score" || a.Priority != PriorityHigh || a.Open ||
				!strings.Contains(a.Title, fmt.Sprintf("from %d to %d", c.before, c.after)) {
				t.Errorf("%d to %d: %+v", c.before, c.after, a)
			}
		}
	}

	// When an item alert is behind the fall, it says the score: one push, not two.
	out := Evaluate("pixel", known(90, Item{"dns", "pass", "medium"}), Report{Score: 50, Items: []Item{{"dns", "fail", "medium"}}}, now)
	if len(out.Alerts) != 1 || out.Alerts[0].Key != "dns" || out.Alerts[0].Priority != PriorityDefault || !strings.Contains(out.Alerts[0].Body, "Score: 50, was 90") {
		t.Errorf("medium item and score together: %+v", out.Alerts)
	}
	out = Evaluate("pixel", known(90, Item{"lock", "pass", "critical"}), Report{Score: 50, Items: []Item{{"lock", "fail", "critical"}}}, now)
	if len(out.Alerts) != 1 || out.Alerts[0].Key != "lock" || !strings.Contains(out.Alerts[0].Body, "Score: 50, was 90") {
		t.Errorf("item and score together: %+v", out.Alerts)
	}
}

func TestRiskyApps(t *testing.T) {
	prev := known(80)
	prev.Apps["com.known"] = []string{"overlay"}
	prev.Apps["com.plain"] = []string{}

	none := Evaluate("pixel", prev, Report{Score: 80, Apps: []App{
		{Package: "com.known", Access: []string{"overlay"}, Source: "play"},
		{Package: "com.plain", Source: "sideload"},
	}}, now)
	if len(none.Alerts) != 0 {
		t.Fatalf("known apps with known access: %+v", none.Alerts)
	}

	one := Evaluate("pixel", prev, Report{Score: 80, Apps: []App{
		{Package: "com.known", Access: []string{"overlay", "accessibility"}, Source: "play"},
	}}, now)
	if len(one.Alerts) != 1 || one.Alerts[0].Rule != RuleRiskyApp || one.Alerts[0].Key != "com.known" ||
		one.Alerts[0].Priority != PriorityHigh || one.Alerts[0].Body != "com.known gained: accessibility" {
		t.Fatalf("an app gaining access: %+v", one.Alerts)
	}

	several := Evaluate("pixel", prev, Report{Score: 80, Apps: []App{
		{Package: "com.zeta", Access: []string{"overlay", "accessibility"}, Source: "sideload"},
		{Package: "com.alpha", Source: "adb"},
		{Package: "com.known", Access: []string{"overlay"}, Source: "play"},
		// Listed twice, as an app in two profiles would be: named once.
		{Package: "com.zeta", Access: []string{"overlay"}, Source: "sideload"},
	}}, now)
	if len(several.Alerts) != 1 {
		t.Fatalf("several new apps must make one alert: %+v", several.Alerts)
	}
	a := several.Alerts[0]
	wantBody := "com.alpha (new, from adb)\ncom.zeta (new, from sideload) has: accessibility, overlay"
	if a.Title != "pixel: 2 apps to review" || a.Body != wantBody || a.Key != "com.alpha+1" {
		t.Errorf("several new apps:\n%+v", a)
	}

	// A restore brings back many apps: still one alert, and a bounded one.
	var many []App
	for i := 0; i < 25; i++ {
		many = append(many, App{Package: fmt.Sprintf("com.app%02d", i), Access: []string{"overlay"}, Source: "play"})
	}
	flood := Evaluate("pixel", prev, Report{Score: 80, Apps: many}, now)
	if len(flood.Alerts) != 1 {
		t.Fatalf("25 new apps: %d alerts", len(flood.Alerts))
	}
	lines := strings.Split(flood.Alerts[0].Body, "\n")
	if len(lines) != maxListed+1 || !strings.HasPrefix(lines[maxListed], "and 15 more") || flood.Alerts[0].Title != "pixel: 25 apps to review" {
		t.Errorf("25 new apps: title %q, %d lines, last %q", flood.Alerts[0].Title, len(lines), lines[len(lines)-1])
	}
}

func TestMergeAccess(t *testing.T) {
	merged, added := MergeAccess([]string{"overlay", "usage"}, []string{"usage", "accessibility", "accessibility"})
	if strings.Join(merged, ",") != "accessibility,overlay,usage" || strings.Join(added, ",") != "accessibility" {
		t.Errorf("merged %v, added %v", merged, added)
	}
	merged, added = MergeAccess(nil, nil)
	if len(merged) != 0 || len(added) != 0 {
		t.Errorf("empty: merged %v, added %v", merged, added)
	}
}

func TestMissed(t *testing.T) {
	threshold, repeat := 12*time.Hour, 24*time.Hour
	ago := func(d time.Duration) *time.Time { t := now.Add(-d); return &t }
	cases := []struct {
		name      string
		silence   time.Duration
		lastAlert *time.Time
		want      bool
	}{
		{"well within the threshold", time.Hour, nil, false},
		{"exactly at the threshold", threshold, nil, false},
		{"just past the threshold", threshold + time.Second, nil, true},
		{"alerted an hour ago", 13 * time.Hour, ago(time.Hour), false},
		{"alerted just under a day ago", 36 * time.Hour, ago(repeat - time.Second), false},
		{"alerted a day ago", 36 * time.Hour, ago(repeat), true},
		{"alerted long ago", 100 * time.Hour, ago(60 * time.Hour), true},
	}
	for _, c := range cases {
		a, due := Missed("pixel", true, now.Add(-c.silence), c.lastAlert, now, threshold, repeat)
		if due != c.want {
			t.Errorf("%s: due=%v, want %v", c.name, due, c.want)
			continue
		}
		if due && (a.Rule != RuleMissedCheckin || a.Priority != PriorityHigh || !a.Open || !strings.Contains(a.Title, "pixel: no check-in for")) {
			t.Errorf("%s: %+v", c.name, a)
		}
	}

	a, _ := Missed("pixel", true, now.Add(-13*time.Hour), nil, now, threshold, repeat)
	if a.Title != "pixel: no check-in for 13 hours" || !strings.Contains(a.Body, "The last report from pixel came at 2026-12-22 15:26 UTC") || !strings.Contains(a.Body, "lost-phone") {
		t.Errorf("wording: %q / %q", a.Title, a.Body)
	}
	a, _ = Missed("pixel", false, now.Add(-13*time.Hour), nil, now, threshold, repeat)
	if !strings.Contains(a.Body, "has not reported since") {
		t.Errorf("never reported: %q", a.Body)
	}
}

func TestReturnAfterSilence(t *testing.T) {
	prev := known(80, Item{"lock", "pass", "critical"})
	prev.Silent = true
	prev.LastHeard = now.Add(-30 * time.Hour)
	out := Evaluate("pixel", prev, Report{Score: 80, Items: []Item{{"lock", "pass", "critical"}}}, now)
	if len(out.Resolved) != 1 || out.Resolved[0] != (Resolved{Rule: RuleMissedCheckin}) {
		t.Fatalf("resolved: %+v", out.Resolved)
	}
	if len(out.Alerts) != 1 || out.Alerts[0].Open || out.Alerts[0].Priority != PriorityLow ||
		out.Alerts[0].Title != "pixel is back online" || !strings.Contains(out.Alerts[0].Body, "30 hours") {
		t.Fatalf("note: %+v", out.Alerts)
	}

	// The same report also goes through the posture rules.
	out = Evaluate("pixel", prev, Report{Score: 40, Items: []Item{{"lock", "fail", "critical"}}}, now)
	if len(out.Alerts) != 2 || out.Alerts[1].Key != "lock" {
		t.Errorf("back online with a failed check: %+v", out.Alerts)
	}

	// Not silent: no note.
	prev.Silent = false
	if out := Evaluate("pixel", prev, Report{Score: 80}, now); len(out.Alerts) != 0 || len(out.Resolved) != 0 {
		t.Errorf("an ordinary report: %+v", out)
	}
}

func TestDeviceEventsSayWhoAndFromWhere(t *testing.T) {
	a := Enrolled("pixel", "0123456789abcdef0123456789abcdef", "10.8.0.2", now)
	for _, want := range []string{"pixel", "10.8.0.2", "0123456789abcdef0123456789abcdef", "2026-12-23 04:26 UTC", "admin.sh revoke"} {
		if !strings.Contains(a.Title+" "+a.Body, want) {
			t.Errorf("the enrollment alert does not say %q: %q / %q", want, a.Title, a.Body)
		}
	}
	if a.Rule != RuleDeviceEvent || a.Priority != PriorityDefault || a.Open {
		t.Errorf("%+v", a)
	}
	r := Revoked("pixel", "0123")
	if r.Rule != RuleDeviceEvent || !strings.Contains(r.Title, "revoked: pixel") || r.Open {
		t.Errorf("%+v", r)
	}
	if Enrolled("a", "1", "x", now).Key == Revoked("a", "1").Key {
		t.Error("enrolled and revoked must not share a key")
	}
}

func TestSpan(t *testing.T) {
	for d, want := range map[time.Duration]string{
		-time.Second:               "0 seconds",
		1 * time.Second:            "1 second",
		90 * time.Second:           "90 seconds",
		2 * time.Minute:            "2 minutes",
		119 * time.Minute:          "119 minutes",
		2 * time.Hour:              "2 hours",
		47*time.Hour + time.Minute: "47 hours",
		48 * time.Hour:             "2 days",
		24 * 30 * time.Hour:        "30 days",
	} {
		if got := Span(d); got != want {
			t.Errorf("Span(%v) = %q, want %q", d, got, want)
		}
	}
}
