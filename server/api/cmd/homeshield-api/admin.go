package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"regexp"
	"text/tabwriter"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/tlscert"
)

const adminUsage = `admin commands:
  enroll-link <device-name>   create a one-time enrollment link, valid 15 minutes
  pin                         print the server certificate's pin and fingerprint
  devices                     list enrolled devices
  revoke <device-id>          revoke a device; its check-ins are refused from then on
  alerts                      list the newest alerts and whether each was pushed
  test-alert                  raise a test alert, to check that pushes arrive
  failures                    show counts of refused requests, by day and reason
  purge                       delete data past its retention period now`

// alertsListed is how many alerts "admin alerts" shows.
const alertsListed = 50

// tokenTTL is how long an enrollment link stays usable.
const tokenTTL = 15 * time.Minute

// warnings is where notes that are not part of a command's output go, so
// that a script reading the output (enroll.sh reads the link) is not disturbed.
var warnings io.Writer = os.Stderr

var deviceNameRe = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$`)

func admin(cfg config, args []string, out io.Writer) error {
	if len(args) == 0 {
		return errors.New(adminUsage)
	}
	ctx := context.Background()

	if args[0] == "pin" {
		pin, err := serverPin(cfg)
		if err != nil {
			return err
		}
		fingerprint, _ := tlscert.Fingerprint(pin)
		certHash, err := tlscert.CertSHA256(cfg.tlsDir)
		if err != nil {
			return err
		}
		fmt.Fprintf(out, "pin: %s\nfingerprint: %s\ncertificate sha256: %s\n", pin, fingerprint, certHash)
		return nil
	}

	db, err := store.Open(ctx, cfg.dbPath())
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer db.Close()
	now := time.Now()

	switch {
	case args[0] == "enroll-link" && len(args) == 2:
		name := args[1]
		if !deviceNameRe.MatchString(name) {
			return errors.New("device name must be 1 to 32 letters, digits, - or _, starting with a letter or digit")
		}
		pin, err := serverPin(cfg)
		if err != nil {
			return err
		}
		devices, err := db.Devices(ctx)
		if err != nil {
			return err
		}
		for _, d := range devices {
			if d.Name == name && !d.Revoked() {
				fmt.Fprintf(warnings, "note: a device named %q is already enrolled (%s). If this link replaces it, revoke the old one afterwards: admin revoke %s\n", name, d.ID, d.ID)
			}
		}
		token, hash, err := auth.NewToken()
		if err != nil {
			return err
		}
		if err := db.CreateToken(ctx, hash, name, now, tokenTTL); err != nil {
			return err
		}
		fmt.Fprintln(out, enrollLink(cfg.url(), pin, token, name))
		return nil

	case args[0] == "devices" && len(args) == 1:
		devices, err := db.Devices(ctx)
		if err != nil {
			return err
		}
		w := tabwriter.NewWriter(out, 0, 0, 2, ' ', 0)
		fmt.Fprintln(w, "ID\tNAME\tSTATE\tENROLLED\tFROM\tLAST SEEN\tSCORE")
		for _, d := range devices {
			state := "active"
			if d.Revoked() {
				state = "revoked " + stamp(d.RevokedAt)
			}
			score := "-"
			if d.LastScore != nil {
				score = fmt.Sprint(*d.LastScore)
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%s\t%s\t%s\t%s\n", d.ID, d.Name, state, stamp(&d.EnrolledAt), d.EnrolledFrom, stamp(d.LastSeenAt), score)
		}
		return w.Flush()

	case args[0] == "revoke" && len(args) == 2:
		if !auth.ValidDeviceID(args[1]) {
			return errors.New("that is not a device ID; see: admin devices")
		}
		if err := db.Revoke(ctx, args[1], now); errors.Is(err, store.ErrNotFound) {
			return errors.New("no device has that ID; see: admin devices")
		} else if err != nil {
			return err
		}
		fmt.Fprintln(out, "revoked", args[1])
		return nil

	case args[0] == "alerts" && len(args) == 1:
		list, err := db.Alerts(ctx, alertsListed)
		if err != nil {
			return err
		}
		names := map[string]string{}
		devices, err := db.Devices(ctx)
		if err != nil {
			return err
		}
		for _, d := range devices {
			names[d.ID] = d.Name
		}
		w := tabwriter.NewWriter(out, 0, 0, 2, ' ', 0)
		fmt.Fprintln(w, "RAISED\tDEVICE\tRULE\tPRIORITY\tPUSHED\tSTATE\tTITLE")
		for _, a := range list {
			device := names[a.DeviceID]
			if device == "" {
				device = "-"
			}
			pushed := stamp(a.DeliveredAt)
			if a.DeliveredAt == nil {
				pushed = fmt.Sprintf("waiting (%d tries)", a.Attempts)
			}
			state := "note"
			switch {
			case a.ResolvedAt == nil:
				state = "open"
			case !a.ResolvedAt.Equal(a.CreatedAt):
				state = "ended " + stamp(a.ResolvedAt)
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%d\t%s\t%s\t%s\n", stamp(&a.CreatedAt), device, a.Rule, a.Priority, pushed, state, a.Title)
		}
		return w.Flush()

	case args[0] == "test-alert" && len(args) == 1:
		if err := db.AddAlert(ctx, alerts.Test(now), now); err != nil {
			return err
		}
		fmt.Fprintln(out, "test alert stored; the server pushes it within a few seconds. See: admin alerts")
		return nil

	case args[0] == "failures" && len(args) == 1:
		failures, err := db.Failures(ctx)
		if err != nil {
			return err
		}
		w := tabwriter.NewWriter(out, 0, 0, 2, ' ', 0)
		fmt.Fprintln(w, "DAY\tREASON\tDEVICE\tCOUNT\tLAST")
		for _, f := range failures {
			device := f.DeviceID
			if device == "" {
				device = "(unknown)"
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%d\t%s\n", f.Day, f.Reason, device, f.Count, stamp(&f.LastAt))
		}
		return w.Flush()

	case args[0] == "purge" && len(args) == 1:
		result, err := db.Purge(ctx, now, cfg.retention)
		if err != nil {
			return err
		}
		fmt.Fprintf(out, "purged: %d check-ins, %d alerts, %d app records, %d enrollment tokens, %d nonces, %d failure counters\n",
			result.Checkins, result.Alerts, result.Apps, result.Tokens, result.Nonces, result.Failures)
		return nil
	}
	return errors.New(adminUsage)
}

func serverPin(cfg config) (string, error) {
	pin, err := tlscert.PinOfFile(cfg.tlsDir)
	if err != nil {
		return "", fmt.Errorf("the server certificate is not there yet; start the server once first (%w)", err)
	}
	return pin, nil
}

// enrollLink builds the link of docs/ARCHITECTURE.md section 3.
func enrollLink(serverURL, pin, token, name string) string {
	q := url.Values{}
	q.Set("u", serverURL)
	q.Set("p", pin)
	q.Set("t", token)
	q.Set("n", name)
	return "homeshield://enroll?" + q.Encode()
}

func stamp(t *time.Time) string {
	if t == nil {
		return "-"
	}
	return t.UTC().Format("2006-01-02 15:04Z")
}
