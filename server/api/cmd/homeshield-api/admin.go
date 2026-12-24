package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/url"
	"regexp"
	"text/tabwriter"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/auth"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/tlscert"
)

const adminUsage = `admin commands:
  enroll-link <device-name>   create a one-time enrollment link, valid 15 minutes
  pin                         print the server certificate's pin and fingerprint
  devices                     list enrolled devices
  revoke <device-id>          revoke a device; its check-ins are refused from then on
  failures                    show counts of refused requests, by day and reason
  purge                       delete data past its retention period now`

// tokenTTL is how long an enrollment link stays usable.
const tokenTTL = 15 * time.Minute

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
		fmt.Fprintf(out, "pin: %s\nfingerprint: %s\n", pin, fingerprint)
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
		fmt.Fprintln(w, "ID\tNAME\tSTATE\tENROLLED\tLAST SEEN\tSCORE")
		for _, d := range devices {
			state := "active"
			if d.Revoked() {
				state = "revoked " + stamp(d.RevokedAt)
			}
			score := "-"
			if d.LastScore != nil {
				score = fmt.Sprint(*d.LastScore)
			}
			fmt.Fprintf(w, "%s\t%s\t%s\t%s\t%s\t%s\n", d.ID, d.Name, state, stamp(&d.EnrolledAt), stamp(d.LastSeenAt), score)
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
		fmt.Fprintf(out, "purged: %d check-ins, %d enrollment tokens, %d nonces, %d failure counters\n",
			result.Checkins, result.Tokens, result.Nonces, result.Failures)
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
