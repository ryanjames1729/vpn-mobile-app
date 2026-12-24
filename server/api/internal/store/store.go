// Package store is the SQLite database: devices, enrollment tokens,
// check-ins, nonces and counters of failed authentication.
// See docs/ARCHITECTURE.md section 7.
package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/url"
	"time"

	_ "modernc.org/sqlite" // the database driver
)

// SchemaVersion is the version this code creates and expects.
const SchemaVersion = 1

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

const schema = `
CREATE TABLE IF NOT EXISTS meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
) STRICT;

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
	if _, err := s.db.ExecContext(ctx, schema); err != nil {
		return fmt.Errorf("create schema: %w", err)
	}
	var found string
	err := s.db.QueryRowContext(ctx, `SELECT value FROM meta WHERE key = 'schema_version'`).Scan(&found)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		_, err = s.db.ExecContext(ctx, `INSERT INTO meta(key, value) VALUES ('schema_version', ?)`, fmt.Sprint(SchemaVersion))
		return err
	case err != nil:
		return err
	case found != fmt.Sprint(SchemaVersion):
		return fmt.Errorf("database has schema version %s, this program expects %d", found, SchemaVersion)
	}
	return nil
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

// Enroll consumes the token and creates the device, as one transaction. If
// two requests race with the same token, exactly one succeeds.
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

// Revoke marks a device revoked. Revoking twice keeps the first time.
func (s *Store) Revoke(ctx context.Context, id string, now time.Time) error {
	res, err := s.db.ExecContext(ctx, `UPDATE devices SET revoked_at = COALESCE(revoked_at, ?) WHERE id = ?`, now.Unix(), id)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// RecordCheckin stores an authenticated report. The nonce is recorded in the
// same transaction: a replayed request stores nothing and returns ErrReplay.
func (s *Store) RecordCheckin(ctx context.Context, deviceID, nonce string, nonceExpires time.Time, score int, payload string, now time.Time) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	res, err := tx.ExecContext(ctx,
		`INSERT INTO nonces(device_id, nonce, expires_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING`,
		deviceID, nonce, nonceExpires.Unix())
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrReplay
	}
	res, err = tx.ExecContext(ctx,
		`UPDATE devices SET last_seen_at = ?, last_score = ? WHERE id = ? AND revoked_at IS NULL`,
		now.Unix(), score, deviceID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrRevoked
	}
	if _, err := tx.ExecContext(ctx,
		`INSERT INTO checkins(device_id, received_at, score, payload) VALUES (?, ?, ?, ?)`,
		deviceID, now.Unix(), score, payload); err != nil {
		return err
	}
	return tx.Commit()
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
	Checkins, Tokens, Nonces, Failures int64
}

// Total is the number of rows removed.
func (p PurgeResult) Total() int64 { return p.Checkins + p.Tokens + p.Nonces + p.Failures }

// Purge deletes what has outlived its retention period:
// check-ins and failure counters older than retention, enrollment tokens 24
// hours past expiry, and nonces past expiry. Devices are never deleted.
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
