// Command homeshield-api is the homeshield server API.
//
//	homeshield-api serve          run the HTTPS server
//	homeshield-api healthcheck    exit 0 if the running server answers
//	homeshield-api admin ...      administration, directly on the database
//
// There is no administrative HTTP API: see docs/ARCHITECTURE.md section 2.6.
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"syscall"
	"time"

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/httpapi"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/notify"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/retention"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/store"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/tlscert"
	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/watchdog"
)

// missedRepeat is how often a missed-check-in alert is raised again while a
// device stays silent.
const missedRepeat = 24 * time.Hour

// deliveryTick is how often waiting alerts are tried again. Alerts raised by
// this process are pushed at once; the tick is for retries, and for alerts
// stored by the admin tool, which is a separate process.
const deliveryTick = 10 * time.Second

type config struct {
	listen    string        // host:port; the host must be an IP address
	dataDir   string        // holds the database
	tlsDir    string        // holds the certificate and its key
	interval  time.Duration // check-in interval told to the phone
	retention time.Duration
	missed    time.Duration // silence that raises a missed-check-in alert
	ntfyURL   string        // where alerts are published
	ntfyTopic string
	ntfyToken string // may only write to the topic; empty means no pushes
}

func (c config) dbPath() string { return filepath.Join(c.dataDir, "homeshield.db") }

// url is the address the phone uses, as written into enrollment links.
func (c config) url() string { return "https://" + c.listen }

func loadConfig() (config, error) {
	c := config{
		listen:  envOr("HS_API_LISTEN", "10.8.0.1:8443"),
		dataDir: envOr("HS_API_DATA_DIR", "/data"),
		tlsDir:  envOr("HS_API_TLS_DIR", "/tls"),
	}
	host, _, err := net.SplitHostPort(c.listen)
	if err != nil || net.ParseIP(host) == nil {
		return c, fmt.Errorf("HS_API_LISTEN must be an IP address and port, got %q", c.listen)
	}
	seconds, err := envInt("HS_CHECKIN_INTERVAL_SECONDS", 3600, 60, 86400)
	if err != nil {
		return c, err
	}
	days, err := envInt("HS_RETENTION_DAYS", 90, 1, 3650)
	if err != nil {
		return c, err
	}
	missed, err := envInt("HS_MISSED_CHECKIN_SECONDS", 43200, 10, 30*86400)
	if err != nil {
		return c, err
	}
	c.interval = time.Duration(seconds) * time.Second
	c.retention = time.Duration(days) * 24 * time.Hour
	c.missed = time.Duration(missed) * time.Second
	c.ntfyURL = envOr("HS_NTFY_URL", "http://127.0.0.1:2587")
	c.ntfyTopic = envOr("HS_NTFY_TOPIC", "hs-alerts")
	c.ntfyToken = os.Getenv("HS_NTFY_PUBLISH_TOKEN")
	if u, err := url.Parse(c.ntfyURL); err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" || u.Path != "" {
		return c, fmt.Errorf("HS_NTFY_URL must be http:// or https:// with a host and no path, got %q", c.ntfyURL)
	}
	return c, nil
}

func envOr(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

func envInt(name string, fallback, low, high int) (int, error) {
	raw := os.Getenv(name)
	if raw == "" {
		return fallback, nil
	}
	v, err := strconv.Atoi(raw)
	if err != nil || v < low || v > high {
		return 0, fmt.Errorf("%s must be a whole number from %d to %d, got %q", name, low, high, raw)
	}
	return v, nil
}

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	cfg, err := loadConfig()
	if err != nil {
		fatal(err)
	}
	switch os.Args[1] {
	case "serve":
		err = serve(cfg)
	case "healthcheck":
		err = healthcheck(cfg)
	case "admin":
		err = admin(cfg, os.Args[2:], os.Stdout)
	default:
		usage()
	}
	if err != nil {
		fatal(err)
	}
}

func usage() {
	fmt.Fprintln(os.Stderr, "usage: homeshield-api serve | healthcheck | admin <command>")
	fmt.Fprintln(os.Stderr, adminUsage)
	os.Exit(2)
}

func fatal(err error) {
	fmt.Fprintln(os.Stderr, "homeshield-api:", err)
	os.Exit(1)
}

func serve(cfg config) error {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()

	host, _, _ := net.SplitHostPort(cfg.listen)
	created, err := tlscert.Ensure(cfg.tlsDir, net.ParseIP(host), time.Now())
	if err != nil {
		return err
	}
	cert, err := tlscert.Load(cfg.tlsDir)
	if err != nil {
		return fmt.Errorf("load certificate: %w", err)
	}
	pin, err := tlscert.PinOfFile(cfg.tlsDir)
	if err != nil {
		return err
	}
	fingerprint, _ := tlscert.Fingerprint(pin)
	if created {
		logger.Info("created the server certificate", "fingerprint", fingerprint)
	}

	db, err := store.Open(ctx, cfg.dbPath())
	if err != nil {
		return fmt.Errorf("open database: %w", err)
	}
	defer db.Close()

	// Hourly, and once at start. Everything it deletes is past its period.
	ticker := time.NewTicker(time.Hour)
	defer ticker.Stop()
	go retention.Run(ctx, db, cfg.retention, time.Now, ticker.C, logger)

	// Alerts. Rows are stored by the request that causes them; these two
	// loops raise the one alert that has no request (silence) and push
	// whatever is waiting.
	wake := make(chan struct{}, 1)
	alertsRaised := func() {
		select {
		case wake <- struct{}{}:
		default:
		}
	}
	guard := watchdog.Config{Threshold: cfg.missed, Repeat: missedRepeat, Grace: min(2*cfg.interval, cfg.missed)}
	if cfg.missed < 2*cfg.interval {
		logger.Warn("HS_MISSED_CHECKIN_SECONDS is less than twice the check-in interval: a single late report will raise an alert")
	}
	watchTicker := time.NewTicker(min(max(cfg.missed/4, time.Second), time.Minute))
	defer watchTicker.Stop()
	go watchdog.Run(ctx, db, guard, time.Now, watchTicker.C, alertsRaised, logger)

	if cfg.ntfyToken == "" {
		logger.Warn("HS_NTFY_PUBLISH_TOKEN is not set: alerts are stored but not pushed")
	} else {
		sender := &notify.Ntfy{URL: cfg.ntfyURL, Topic: cfg.ntfyTopic, Token: cfg.ntfyToken, Client: &http.Client{Timeout: 5 * time.Second}}
		deliverTicker := time.NewTicker(deliveryTick)
		defer deliverTicker.Stop()
		go notify.Run(ctx, db, sender, time.Now, deliverTicker.C, wake, logger)
	}

	server := &http.Server{
		Addr: cfg.listen,
		Handler: httpapi.New(httpapi.Config{
			Store:    db,
			Now:      time.Now,
			Interval: cfg.interval,
			// Refused requests counted per source address: a burst of 30,
			// then one every 10 seconds. Beyond that they get a 429.
			FailureLimiter: httpapi.NewRateLimiter(0.1, 30),
			// Reports stored per device: a burst of 20, then one a minute.
			// The phone sends one an hour, plus one when something changes.
			DeviceLimiter: httpapi.NewRateLimiter(1.0/60, 20),
			AlertsRaised:  alertsRaised,
			Log:           logger,
		}),
		TLSConfig:         &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}},
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      15 * time.Second,
		IdleTimeout:       60 * time.Second,
		MaxHeaderBytes:    16 * 1024,
		// Failed handshakes (a scan, a client without the pin) are noise.
		ErrorLog: log.New(io.Discard, "", 0),
	}

	failed := make(chan error, 1)
	go func() { failed <- server.ListenAndServeTLS("", "") }()
	logger.Info("listening", "address", cfg.listen, "fingerprint", fingerprint,
		"interval_seconds", int(cfg.interval/time.Second), "retention_days", int(cfg.retention/(24*time.Hour)),
		"missed_checkin_seconds", int(cfg.missed/time.Second))

	select {
	case err := <-failed:
		return err
	case <-ctx.Done():
	}
	shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := server.Shutdown(shutdown); err != nil && !errors.Is(err, context.DeadlineExceeded) {
		return err
	}
	logger.Info("stopped")
	return nil
}

// healthcheck asks the running server for /healthz, accepting only this
// server's own certificate.
func healthcheck(cfg config) error {
	pin, err := tlscert.PinOfFile(cfg.tlsDir)
	if err != nil {
		return err
	}
	tlsConfig, err := tlscert.ClientConfig(pin)
	if err != nil {
		return err
	}
	client := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{TLSClientConfig: tlsConfig}}
	resp, err := client.Get(cfg.url() + "/healthz")
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("healthz answered %d", resp.StatusCode)
	}
	return nil
}
