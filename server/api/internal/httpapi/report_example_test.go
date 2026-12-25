package httpapi

import (
	"os"
	"path/filepath"
	"reflect"
	"testing"
)

// testdata/report-example.json is written by the Android app's own report
// builder: a unit test there fails if the app's output stops matching the
// file byte for byte. Here the server's validator reads the same bytes. So a
// change on either side that the other would not accept fails a test.
func TestReportExampleFromTheApp(t *testing.T) {
	body, err := os.ReadFile(filepath.Join("..", "..", "..", "..", "testdata", "report-example.json"))
	if err != nil {
		t.Fatal(err)
	}
	report, err := ParseReport(body)
	if err != nil {
		t.Fatalf("the server refuses the app's report: %v", err)
	}
	if report.AppVersion != "0.3.0" || *report.Posture.Score != 87 || report.Apps.Total != 6 {
		t.Errorf("read version %q, score %d, total %d", report.AppVersion, *report.Posture.Score, report.Apps.Total)
	}
	if len(report.Posture.Items) != 13 {
		t.Errorf("read %d posture items, want the app's 13", len(report.Posture.Items))
	}
	states := map[string]string{}
	for _, item := range report.Posture.Items {
		states[item.ID] = item.State + "/" + item.Severity
	}
	for id, want := range map[string]string{
		"usb_debugging": "fail/high", "vpn_lockdown": "unknown/high", "lock_screen_set": "pass/critical", "developer_options": "fail/medium",
	} {
		if states[id] != want {
			t.Errorf("item %s read as %q, want %q", id, states[id], want)
		}
	}
	want := []RiskyApp{
		{Package: "com.android.dialer", Access: []string{"overlay"}, AccessBasis: "granted", Source: "preinstalled"},
		{Package: "com.example.asker", Access: []string{"usage_access"}, AccessBasis: "requested", Source: "play"},
		{Package: "com.example.drawer", Access: []string{"accessibility", "all_files", "overlay"}, AccessBasis: "granted", Source: "play"},
		{Package: "org.side.tool", Access: []string{}, Source: "adb"},
	}
	if !reflect.DeepEqual(report.Apps.Risky, want) {
		t.Errorf("apps read as %+v", report.Apps.Risky)
	}
	// What the alert rules will see.
	forAlerts := report.ForAlerts()
	if forAlerts.Score != 87 || len(forAlerts.Items) != 13 || len(forAlerts.Apps) != 4 {
		t.Errorf("alert rules would see score %d, %d items, %d apps", forAlerts.Score, len(forAlerts.Items), len(forAlerts.Apps))
	}
}
