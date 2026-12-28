// Package store is the SQLite database: devices, enrollment tokens,
// check-ins, nonces, counters of failed authentication, and the alerts with
// the state their rules need. See docs/ARCHITECTURE.md section 7.
package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/url"
	"strings"
	"time"

	_ "modernc.org/sqlite" // the database driver

	"github.com/ryanjames1729/vpn-mobile-app/server/api/internal/alerts"
)

// SchemaVersion is the version this code creates and expects. An older
// database is brought up to it when opened; a newer one is refused.
const SchemaVersion = 2

var (
	// ErrNotFound means the row asked for does not exist.
	ErrNotFound = errors.New("not found")
	// ErrTokenUnusable means the enrollment token is unknown, expired or used.
	ErrTokenUnusable = errors.New("enrollment token is unknown, expired or already used")
	// ErrTokenUsed is the "already used" case of ErrTokenUnusable. It is told
	// apart only for the owner's benefit (counters and logs): a token used by
	// someone else is the sign that an enrollment link leaked. The client is
	// never told the difference.
	ErrTokenUsed = fmt.Errorf("%w (used)", ErrTokenUnusable)
	// ErrReplay means the nonce was already used by this device.
	ErrReplay = errors.New("nonce already used")
	// ErrRevoked means the device was revoked while the request was in flight.
	ErrRevoked = errors.New("device is revoked")
)

// Store wraps the database handle.
type Store struct {
	db *sql.DB
}

// migrations[n] takes a database from schema version n to n+1. A step is
// never edited once released; a change to the schema is a new step.
var migrations = []string{schemaV1, schemaV2}

const metaTable = `
CREATE TABLE IF NOT EXISTS meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
) STRICT;
`

const schemaV1 = `
CREATE TABLE IF NOT EXISTS devices (
  id           TEXT PRIMARY KEY,
  name         TEXT NOT NULL,
  public_key   BLOB NOT NULL,           -- DER SubjectPublicKeyInfo
  attestation  TEXT NOT NULL,           -- JSON array of base64 DER certificates; stored, not verified in v1
  enrolled_at  INTEGER NOT NULL,
  enrolled_from TEXT NOT NULL,          -- tunnel address the enrollment came from
  revoked_at   INTEGER,
  last_seen_at INTEGER,
  last_score   INTEGER
) STRICT;

CREATE TABLE IF NOT EXISTS enroll_tokens (
  token_hash  BLOB PRIMARY KEY,         -- SHA-256 of the token; the token itself is never stored
  device_name TEXT NOT NULL,
  created_at  INTEGER NOT NULL,
  expires_at  INTEGER NOT NULL,
  used_at     INTEGER
) STRICT;

CREATE TABLE IF NOT EXISTS checkins (
  id          INTEGER PRIMARY KEY,
  device_id   TEXT NOT NULL REFERENCES devices(id),
  received_at INTEGER NOT NULL,
  score       INTEGER NOT NULL,
  payload     TEXT NOT NULL
) STRICT;
CREATE INDEX IF NOT EXISTS checkins_by_time ON checkins(received_at);
CREATE INDEX IF NOT EXISTS checkins_by_device ON checkins(device_id, received_at);

CREATE TABLE IF NOT EXISTS nonces (
  device_id  TEXT NOT NULL,
  nonce      TEXT NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (device_id, nonce)
) STRICT;
CREATE INDEX IF NOT EXISTS nonces_by_expiry ON nonces(expires_at);

CREATE TABLE IF NOT EXISTS auth_failures (
  day       TEXT NOT NULL,              -- UTC date, YYYY-MM-DD
  reason    TEXT NOT NULL,
  device_id TEXT NOT NULL,              -- empty when the device is unknown
  count     INTEGER NOT NULL,
  last_at   INTEGER NOT NULL,
  PRIMARY KEY (day, reason, device_id)
) STRICT;
`

// Version 2: alerts, and what their rules compare a new report with.
const schemaV2 = `
CREATE TABLE item_state (
  device_id TEXT NOT NULL REFERENCES devices(id),
  item_id   TEXT NOT NULL,
  state     TEXT NOT NULL,              -- pass, fail or unknown
  severity  TEXT NOT NULL,
  since     INTEGER NOT NULL,           -- when it entered this state
  PRIMARY KEY (device_id, item_id)
) STRICT;

CREATE TABLE known_risky_apps (
  device_id  TEXT NOT NULL REFERENCES devices(id),
  package    TEXT NOT NULL,
  access     TEXT NOT NULL,             -- every kind of access seen so far, sorted, comma-separated
  first_seen INTEGER NOT NULL,
  last_seen  INTEGER NOT NULL,
  PRIMARY KEY (device_id, package)
) STRICT;
CREATE INDEX known_risky_apps_by_last_seen ON known_risky_apps(last_seen);

CREATE TABLE alerts (
  id           INTEGER PRIMARY KEY,
  device_id    TEXT NOT NULL,           -- empty for an alert about no device (a test alert)
  rule         TEXT NOT NULL,
  key          TEXT NOT NULL,           -- what it is about, within the rule
  priority     INTEGER NOT NULL,        -- 1 (lowest) to 5 (urgent)
  title        TEXT NOT NULL,
  body         TEXT NOT NULL,
  created_at   INTEGER NOT NULL,
  delivered_at INTEGER,                 -- when the push was accepted; NULL while waiting
  attempts     INTEGER NOT NULL DEFAULT 0,
  resolved_at  INTEGER                  -- NULL while the condition lasts
) STRICT;
CREATE INDEX alerts_by_time ON alerts(created_at);
CREATE INDEX alerts_waiting ON alerts(id) WHERE delivered_at IS NULL;
CREATE INDEX alerts_open ON alerts(device_id, rule) WHERE resolved_at IS NULL;
`

// Open opens (and if needed creates) the database at path.
func Open(ctx context.Context, path string) (*Store, error) {
	query := url.Values{}
	query.Add("_pragma", "busy_timeout(5000)")
	query.Add("_pragma", "journal_mode(WAL)")
	query.Add("_pragma", "foreign_keys(1)")
	// FULL: a commit survives power loss. Recorded nonces must not be lost,
	// or a restart would reopen a replay window.
	query.Add("_pragma", "synchronous(FULL)")
	// BEGIN IMMEDIATE: a transaction takes the write lock at once, so two
	// writers queue instead of one failing half way.
	query.Add("_txlock", "immediate")
	db, err := sql.Open("sqlite", "file:"+path+"?"+query.Encode())
	if err != nil {
		return nil, err
	}
	// One connection. The load is one phone; this removes every question
	// about concurrent writers inside one process.
	db.SetMaxOpenConns(1)

	s := &Store{db: db}
	if err := s.migrate(ctx); err != nil {
		db.Close()
		return nil, err
	}
	return s, nil
}

// Close closes the database.
func (s *Store) Close() error { return s.db.Close() }

func (s *Store) migrate(ctx context.Context) error {
	if _, err := s.db.ExecContext(ctx, metaTable); err != nil {
		return fmt.Errorf("create schema: %w", err)
	}
	version := 0
	err := s.db.QueryRowContext(ctx, `SELECT CAST(value AS INTEGER) FROM meta WHERE key = 'schema_version'`).Scan(&version)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	if version > SchemaVersion {
		return fmt.Errorf("database has schema version %d, this program expects %d or older; it was written by a newer version and is left untouched", version, SchemaVersion)
	}
	// One transaction per step: a step that fails half way leaves the
	// database at the version before it.
	for ; version < SchemaVersion; version++ {
		if err := s.migrateStep(ctx, version); err != nil {
			return fmt.Errorf("upgrade schema from version %d: %w", version, err)
		}
	}
	return nil
}

func (s *Store) migrateStep(ctx context.Context, from int) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, migrations[from]); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx,
		`INSERT INTO meta(key, value) VALUES ('schema_version', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value`,
		fmt.Sprint(from+1)); err != nil {
		return err
	}
	return tx.Commit()
}

// Device is one enrolled phone.
type Device struct {
	ID         string
	Name       string
	PublicKey  []byte
	EnrolledAt time.Time
	// EnrolledFrom is the tunnel address the enrollment request came from.
	EnrolledFrom string
	RevokedAt    *time.Time
	LastSeenAt   *time.Time
	LastScore    *int
}

// Revoked reports whether the device has been revoked.
func (d Device) Revoked() bool { return d.RevokedAt != nil }

// CreateToken stores the hash of a new enrollment token.
func (s *Store) CreateToken(ctx context.Context, hash []byte, deviceName string, now time.Time, ttl time.Duration) error {
	_, err := s.db.ExecContext(ctx,
		`INSERT INTO enroll_tokens(token_hash, device_name, created_at, expires_at) VALUES (?, ?, ?, ?)`,
		hash, deviceName, now.Unix(), now.Add(ttl).Unix())
	return err
}

// TokenDeviceName returns the device name of a usable token, or
// ErrTokenUnusable. It does not consume the token; Enroll does.
func (s *Store) TokenDeviceName(ctx context.Context, hash []byte, now time.Time) (string, error) {
	return tokenState(ctx, s.db, hash, now)
}

// tokenState returns the device name of a usable token, ErrTokenUsed for a
// used one, and ErrTokenUnusable for an unknown or expired one.
func tokenState(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, hash []byte, now time.Time) (string, error) {
	var name string
	var expires int64
	var used sql.NullInt64
	err := q.QueryRowContext(ctx,
		`SELECT device_name, expires_at, used_at FROM enroll_tokens WHERE token_hash = ?`, hash).Scan(&name, &expires, &used)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return "", ErrTokenUnusable
	case err != nil:
		return "", err
	case used.Valid:
		return "", ErrTokenUsed
	case expires <= now.Unix():
		return "", ErrTokenUnusable
	}
	return name, nil
}

// Enroll consumes the token, creates the device and records the "device
// enrolled" alert, as one transaction. If two requests race with the same
// token, exactly one succeeds.
func (s *Store) Enroll(ctx context.Context, tokenHash []byte, deviceID string, publicKey []byte, attestationJSON, from string, now time.Time) (Device, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, err
	}
	defer tx.Rollback()

	var name string
	err = tx.QueryRowContext(ctx,
		`UPDATE enroll_tokens SET used_at = ? WHERE token_hash = ? AND used_at IS NULL AND expires_at > ? RETURNING device_name`,
		now.Unix(), tokenHash, now.Unix()).Scan(&name)
	if errors.Is(err, sql.ErrNoRows) {
		// Say which kind of unusable it is (used, or unknown/expired).
		if _, stateErr := tokenState(ctx, tx, tokenHash, now); stateErr != nil {
			return Device{}, stateErr
		}
		return Device{}, ErrTokenUnusable
	}
	if err != nil {
		return Device{}, err
	}
	if _, err := tx.ExecContext(ctx,
		`INSERT INTO devices(id, name, public_key, attestation, enrolled_at, enrolled_from) VALUES (?, ?, ?, ?, ?, ?)`,
		deviceID, name, publicKey, attestationJSON, now.Unix(), from); err != nil {
		return Device{}, err
	}
	if err := insertAlert(ctx, tx, deviceID, alerts.Enrolled(name, deviceID, from, now), now); err != nil {
		return Device{}, err
	}
	if err := tx.Commit(); err != nil {
		return Device{}, err
	}
	return Device{ID: deviceID, Name: name, PublicKey: publicKey, EnrolledAt: now, EnrolledFrom: from}, nil
}

const deviceColumns = `id, name, public_key, enrolled_at, enrolled_from, revoked_at, last_seen_at, last_score`

func scanDevice(row interface{ Scan(...any) error }) (Device, error) {
	var d Device
	var enrolled int64
	var revoked, seen, score sql.NullInt64
	if err := row.Scan(&d.ID, &d.Name, &d.PublicKey, &enrolled, &d.EnrolledFrom, &revoked, &seen, &score); err != nil {
		return Device{}, err
	}
	d.EnrolledAt = time.Unix(enrolled, 0).UTC()
	if revoked.Valid {
		t := time.Unix(revoked.Int64, 0).UTC()
		d.RevokedAt = &t
	}
	if seen.Valid {
		t := time.Unix(seen.Int64, 0).UTC()
		d.LastSeenAt = &t
	}
	if score.Valid {
		v := int(score.Int64)
		d.LastScore = &v
	}
	return d, nil
}

// Device returns one device, revoked or not, or ErrNotFound.
func (s *Store) Device(ctx context.Context, id string) (Device, error) {
	d, err := scanDevice(s.db.QueryRowContext(ctx, `SELECT `+deviceColumns+` FROM devices WHERE id = ?`, id))
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	return d, err
}

// Devices lists every device, oldest first.
func (s *Store) Devices(ctx context.Context) ([]Device, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT `+deviceColumns+` FROM devices ORDER BY enrolled_at, id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Device
	for rows.Next() {
		d, err := scanDevice(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, d)
	}
	return out, rows.Err()
}

// Revoke marks a device revoked, closes its open alerts and records the
// "device revoked" alert. Revoking twice keeps the first time and alerts once.
func (s *Store) Revoke(ctx context.Context, id string, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	var name string
	var revoked sql.NullInt64
	err = tx.QueryRowContext(ctx, `SELECT name, revoked_at FROM devices WHERE id = ?`, id).Scan(&name, &revoked)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	if revoked.Valid {
		return nil
	}
	if _, err := tx.ExecContext(ctx, `UPDATE devices SET revoked_at = ? WHERE id = ?`, now.Unix(), id); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx,
		`UPDATE alerts SET resolved_at = ? WHERE device_id = ? AND resolved_at IS NULL`, now.Unix(), id); err != nil {
		return err
	}
	if err := insertAlert(ctx, tx, id, alerts.Revoked(name, id), now); err != nil {
		return err
	}
	return tx.Commit()
}

// RecordCheckin stores an authenticated report, applies the alert rules to
// it and stores the alerts they raise, as one transaction. It returns how
// many alerts were raised. The nonce is recorded in the same transaction: a
// replayed request stores nothing and returns ErrReplay.
func (s *Store) RecordCheckin(ctx context.Context, deviceID, nonce string, nonceExpires time.Time, report alerts.Report, payload string, now time.Time) (int, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	res, err := tx.ExecContext(ctx,
		`INSERT INTO nonces(device_id, nonce, expires_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING`,
		deviceID, nonce, nonceExpires.Unix())
	if err != nil {
		return 0, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return 0, ErrReplay
	}

	// What was known before this report.
	var name string
	var enrolled int64
	var seen, score sql.NullInt64
	err = tx.QueryRowContext(ctx,
		`SELECT name, enrolled_at, last_seen_at, last_score FROM devices WHERE id = ? AND revoked_at IS NULL`, deviceID).
		Scan(&name, &enrolled, &seen, &score)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, ErrRevoked
	}
	if err != nil {
		return 0, err
	}
	prev, err := previous(ctx, tx, deviceID)
	if err != nil {
		return 0, err
	}
	prev.First = !seen.Valid
	prev.Score = int(score.Int64)
	prev.LastHeard = time.Unix(enrolled, 0)
	if seen.Valid {
		prev.LastHeard = time.Unix(seen.Int64, 0)
	}

	outcome := alerts.Evaluate(name, prev, report, now)

	if _, err := tx.ExecContext(ctx,
		`UPDATE devices SET last_seen_at = ?, last_score = ? WHERE id = ?`, now.Unix(), report.Score, deviceID); err != nil {
		return 0, err
	}
	if _, err := tx.ExecContext(ctx,
		`INSERT INTO checkins(device_id, received_at, score, payload) VALUES (?, ?, ?, ?)`,
		deviceID, now.Unix(), report.Score, payload); err != nil {
		return 0, err
	}
	for _, item := range report.Items {
		// "since" moves only when the state changes.
		if _, err := tx.ExecContext(ctx,
			`INSERT INTO item_state(device_id, item_id, state, severity, since) VALUES (?, ?, ?, ?, ?)
			 ON CONFLICT(device_id, item_id) DO UPDATE SET
			   since = CASE WHEN item_state.state = excluded.state THEN item_state.since ELSE excluded.since END,
			   state = excluded.state, severity = excluded.severity`,
			deviceID, item.ID, item.State, item.Severity, now.Unix()); err != nil {
			return 0, err
		}
	}
	for _, app := range report.Apps {
		merged, _ := alerts.MergeAccess(prev.Apps[app.Package], app.Access)
		// A package listed twice in one report: the second entry must see
		// what the first one added.
		prev.Apps[app.Package] = merged
		if _, err := tx.ExecContext(ctx,
			`INSERT INTO known_risky_apps(device_id, package, access, first_seen, last_seen) VALUES (?, ?, ?, ?, ?)
			 ON CONFLICT(device_id, package) DO UPDATE SET access = excluded.access, last_seen = excluded.last_seen`,
			deviceID, app.Package, strings.Join(merged, ","), now.Unix(), now.Unix()); err != nil {
			return 0, err
		}
	}
	for _, r := range outcome.Resolved {
		query := `UPDATE alerts SET resolved_at = ? WHERE device_id = ? AND rule = ? AND resolved_at IS NULL`
		args := []any{now.Unix(), deviceID, r.Rule}
		if r.Key != "" {
			query += ` AND key = ?`
			args = append(args, r.Key)
		}
		if _, err := tx.ExecContext(ctx, query, args...); err != nil {
			return 0, err
		}
	}
	for _, a := range outcome.Alerts {
		if err := insertAlert(ctx, tx, deviceID, a, now); err != nil {
			return 0, err
		}
	}
	return len(outcome.Alerts), tx.Commit()
}

// previous loads what the alert rules compare a new report with.
func previous(ctx context.Context, tx *sql.Tx, deviceID string) (alerts.Previous, error) {
	prev := alerts.Previous{
		Items:       map[string]alerts.Item{},
		Apps:        map[string][]string{},
		OpenPosture: map[string]bool{},
	}
	rows, err := tx.QueryContext(ctx, `SELECT item_id, state, severity FROM item_state WHERE device_id = ?`, deviceID)
	if err != nil {
		return prev, err
	}
	for rows.Next() {
		var item alerts.Item
		if err := rows.Scan(&item.ID, &item.State, &item.Severity); err != nil {
			rows.Close()
			return prev, err
		}
		prev.Items[item.ID] = item
	}
	if err := rows.Close(); err != nil {
		return prev, err
	}

	rows, err = tx.QueryContext(ctx, `SELECT package, access FROM known_risky_apps WHERE device_id = ?`, deviceID)
	if err != nil {
		return prev, err
	}
	for rows.Next() {
		var pkg, access string
		if err := rows.Scan(&pkg, &access); err != nil {
			rows.Close()
			return prev, err
		}
		prev.Apps[pkg] = []string{}
		if access != "" {
			prev.Apps[pkg] = strings.Split(access, ",")
		}
	}
	if err := rows.Close(); err != nil {
		return prev, err
	}

	rows, err = tx.QueryContext(ctx, `SELECT rule, key FROM alerts WHERE device_id = ? AND resolved_at IS NULL`, deviceID)
	if err != nil {
		return prev, err
	}
	for rows.Next() {
		var rule, key string
		if err := rows.Scan(&rule, &key); err != nil {
			rows.Close()
			return prev, err
		}
		switch rule {
		case alerts.RulePostureDrop:
			prev.OpenPosture[key] = true
		case alerts.RuleMissedCheckin:
			prev.Silent = true
		}
	}
	return prev, rows.Close()
}

// insertAlert stores one alert. A note is stored already resolved.
func insertAlert(ctx context.Context, tx *sql.Tx, deviceID string, a alerts.Alert, now time.Time) error {
	var resolved any = now.Unix()
	if a.Open {
		resolved = nil
	}
	_, err := tx.ExecContext(ctx,
		`INSERT INTO alerts(device_id, rule, key, priority, title, body, created_at, resolved_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
		deviceID, a.Rule, a.Key, a.Priority, a.Title, a.Body, now.Unix(), resolved)
	return err
}

// AddAlert stores an alert that comes from no report: a test alert.
func (s *Store) AddAlert(ctx context.Context, a alerts.Alert, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := insertAlert(ctx, tx, "", a, now); err != nil {
		return err
	}
	return tx.Commit()
}

// RaiseMissed records a missed-check-in alert for every device that has been
// silent for longer than threshold and has no such alert newer than repeat.
// It returns how many it raised.
func (s *Store) RaiseMissed(ctx context.Context, now time.Time, threshold, repeat time.Duration) (int, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()

	type candidate struct {
		id, name  string
		reported  bool
		lastHeard time.Time
		lastAlert *time.Time
	}
	rows, err := tx.QueryContext(ctx,
		`SELECT d.id, d.name, d.last_seen_at IS NOT NULL, COALESCE(d.last_seen_at, d.enrolled_at),
		        (SELECT MAX(a.created_at) FROM alerts a WHERE a.device_id = d.id AND a.rule = ? AND a.resolved_at IS NULL)
		 FROM devices d WHERE d.revoked_at IS NULL ORDER BY d.enrolled_at, d.id`, alerts.RuleMissedCheckin)
	if err != nil {
		return 0, err
	}
	var candidates []candidate
	for rows.Next() {
		var c candidate
		var heard int64
		var alerted sql.NullInt64
		if err := rows.Scan(&c.id, &c.name, &c.reported, &heard, &alerted); err != nil {
			rows.Close()
			return 0, err
		}
		c.lastHeard = time.Unix(heard, 0)
		if alerted.Valid {
			t := time.Unix(alerted.Int64, 0)
			c.lastAlert = &t
		}
		candidates = append(candidates, c)
	}
	if err := rows.Close(); err != nil {
		return 0, err
	}

	raised := 0
	for _, c := range candidates {
		alert, due := alerts.Missed(c.name, c.reported, c.lastHeard, c.lastAlert, now, threshold, repeat)
		if !due {
			continue
		}
		if err := insertAlert(ctx, tx, c.id, alert, now); err != nil {
			return 0, err
		}
		raised++
	}
	return raised, tx.Commit()
}

// StoredAlert is one row of the alert history.
type StoredAlert struct {
	ID          int64
	DeviceID    string
	Rule        string
	Key         string
	Priority    int
	Title       string
	Body        string
	CreatedAt   time.Time
	DeliveredAt *time.Time
	Attempts    int
	ResolvedAt  *time.Time
}

const alertColumns = `id, device_id, rule, key, priority, title, body, created_at, delivered_at, attempts, resolved_at`

func scanAlerts(rows *sql.Rows) ([]StoredAlert, error) {
	defer rows.Close()
	var out []StoredAlert
	for rows.Next() {
		var a StoredAlert
		var created int64
		var delivered, resolved sql.NullInt64
		if err := rows.Scan(&a.ID, &a.DeviceID, &a.Rule, &a.Key, &a.Priority, &a.Title, &a.Body, &created, &delivered, &a.Attempts, &resolved); err != nil {
			return nil, err
		}
		a.CreatedAt = time.Unix(created, 0).UTC()
		if delivered.Valid {
			t := time.Unix(delivered.Int64, 0).UTC()
			a.DeliveredAt = &t
		}
		if resolved.Valid {
			t := time.Unix(resolved.Int64, 0).UTC()
			a.ResolvedAt = &t
		}
		out = append(out, a)
	}
	return out, rows.Err()
}

// Undelivered lists alerts whose push has not been accepted yet, oldest first.
func (s *Store) Undelivered(ctx context.Context, limit int) ([]StoredAlert, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT `+alertColumns+` FROM alerts WHERE delivered_at IS NULL ORDER BY id LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	return scanAlerts(rows)
}

// MarkDelivered records that an alert's push was accepted.
func (s *Store) MarkDelivered(ctx context.Context, id int64, now time.Time) error {
	_, err := s.db.ExecContext(ctx,
		`UPDATE alerts SET delivered_at = ?, attempts = attempts + 1 WHERE id = ? AND delivered_at IS NULL`, now.Unix(), id)
	return err
}

// MarkAttempt records a push that failed. The alert stays waiting.
func (s *Store) MarkAttempt(ctx context.Context, id int64) error {
	_, err := s.db.ExecContext(ctx, `UPDATE alerts SET attempts = attempts + 1 WHERE id = ?`, id)
	return err
}

// Alerts lists the newest alerts, newest first.
func (s *Store) Alerts(ctx context.Context, limit int) ([]StoredAlert, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT `+alertColumns+` FROM alerts ORDER BY id DESC LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	return scanAlerts(rows)
}

// CountFailure adds one to today's counter for a kind of failed
// authentication. deviceID must be empty unless the device is known, so that
// a stranger cannot fill the table with made-up IDs.
func (s *Store) CountFailure(ctx context.Context, reason, deviceID string, now time.Time) error {
	_, err := s.db.ExecContext(ctx,
		`INSERT INTO auth_failures(day, reason, device_id, count, last_at) VALUES (?, ?, ?, 1, ?)
		 ON CONFLICT(day, reason, device_id) DO UPDATE SET count = count + 1, last_at = excluded.last_at`,
		now.UTC().Format("2006-01-02"), reason, deviceID, now.Unix())
	return err
}

// Failure is one row of the failed-authentication counters.
type Failure struct {
	Day      string
	Reason   string
	DeviceID string
	Count    int
	LastAt   time.Time
}

// Failures lists the counters, newest day first.
func (s *Store) Failures(ctx context.Context) ([]Failure, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT day, reason, device_id, count, last_at FROM auth_failures ORDER BY day DESC, reason, device_id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Failure
	for rows.Next() {
		var f Failure
		var last int64
		if err := rows.Scan(&f.Day, &f.Reason, &f.DeviceID, &f.Count, &last); err != nil {
			return nil, err
		}
		f.LastAt = time.Unix(last, 0).UTC()
		out = append(out, f)
	}
	return out, rows.Err()
}

// CheckinCount returns how many check-ins are stored for a device.
func (s *Store) CheckinCount(ctx context.Context, deviceID string) (int, error) {
	var n int
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM checkins WHERE device_id = ?`, deviceID).Scan(&n)
	return n, err
}

// PurgeResult says how many rows a purge removed from each table.
type PurgeResult struct {
	Checkins, Tokens, Nonces, Failures, Alerts, Apps int64
}

// Total is the number of rows removed.
func (p PurgeResult) Total() int64 {
	return p.Checkins + p.Tokens + p.Nonces + p.Failures + p.Alerts + p.Apps
}

// Purge deletes what has outlived its retention period:
// check-ins, alerts and failure counters older than retention, apps not
// listed in a report for that long, enrollment tokens 24 hours past expiry,
// and nonces past expiry. Devices are never deleted.
//
// One kind of old alert is kept: the newest alert of each device, rule and
// key that is still open. It is not history but the current state, "this is
// wrong and has not been put right", and the rules read it to say "back to
// normal" later and to avoid raising the same alert again.
func (s *Store) Purge(ctx context.Context, now time.Time, retention time.Duration) (PurgeResult, error) {
	var out PurgeResult
	cutoff := now.Add(-retention)
	steps := []struct {
		into  *int64
		query string
		arg   any
	}{
		{&out.Checkins, `DELETE FROM checkins WHERE received_at < ?`, cutoff.Unix()},
		{&out.Tokens, `DELETE FROM enroll_tokens WHERE expires_at < ?`, now.Add(-24 * time.Hour).Unix()},
		{&out.Nonces, `DELETE FROM nonces WHERE expires_at < ?`, now.Unix()},
		{&out.Failures, `DELETE FROM auth_failures WHERE last_at < ?`, cutoff.Unix()},
		{&out.Alerts, `DELETE FROM alerts WHERE created_at < ? AND (resolved_at IS NOT NULL OR id NOT IN (
			SELECT MAX(id) FROM alerts WHERE resolved_at IS NULL GROUP BY device_id, rule, key))`, cutoff.Unix()},
		{&out.Apps, `DELETE FROM known_risky_apps WHERE last_seen < ?`, cutoff.Unix()},
	}
	for _, step := range steps {
		res, err := s.db.ExecContext(ctx, step.query, step.arg)
		if err != nil {
			return out, err
		}
		*step.into, _ = res.RowsAffected()
	}
	return out, nil
}
