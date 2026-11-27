package main

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"
)

var (
	errNotFound       = errors.New("not found")
	errConflict       = errors.New("conflict")
	errForbidden      = errors.New("forbidden")
	errAlreadyFriends = errors.New("already friends")
)

// Store keeps everything the server knows. By design that is very little: accounts with their
// public keys, friendships, and encrypted messages that are waiting to be picked up.
type Store struct {
	db      *sql.DB
	blobDir string
}

type User struct {
	ID           string
	Username     string
	BoxKey       []byte
	SignKey      []byte
	PushEndpoint string
	CreatedAt    int64
}

type FriendRequest struct {
	ID        string
	Other     User
	CreatedAt int64
}

type Friend struct {
	User
	Since int64
}

type Message struct {
	ID        string
	SenderID  string
	Envelope  []byte
	BlobID    string
	BlobSize  int64
	CreatedAt int64
}

type Recipient struct {
	UserID   string
	Envelope []byte
}

const schema = `
CREATE TABLE IF NOT EXISTS users (
	id TEXT PRIMARY KEY,
	username TEXT NOT NULL UNIQUE,
	box_key BLOB NOT NULL,
	sign_key BLOB NOT NULL,
	token_hash BLOB NOT NULL UNIQUE,
	push_endpoint TEXT NOT NULL DEFAULT '',
	created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS friend_requests (
	id TEXT PRIMARY KEY,
	from_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	to_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	created_at INTEGER NOT NULL,
	UNIQUE (from_id, to_id)
);
CREATE TABLE IF NOT EXISTS friendships (
	user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	friend_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	created_at INTEGER NOT NULL,
	PRIMARY KEY (user_id, friend_id)
);
CREATE TABLE IF NOT EXISTS blobs (
	id TEXT PRIMARY KEY,
	owner_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	size INTEGER NOT NULL,
	attached INTEGER NOT NULL DEFAULT 0,
	created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS messages (
	id TEXT PRIMARY KEY,
	sender_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	recipient_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	envelope BLOB NOT NULL,
	blob_id TEXT REFERENCES blobs(id) ON DELETE CASCADE,
	created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS messages_recipient ON messages (recipient_id, created_at);
CREATE INDEX IF NOT EXISTS messages_blob ON messages (blob_id);
`

func OpenStore(dataDir string) (*Store, error) {
	blobDir := filepath.Join(dataDir, "blobs")
	if err := os.MkdirAll(blobDir, 0o700); err != nil {
		return nil, err
	}
	dsn := "file:" + filepath.Join(dataDir, "snapcrack.db") +
		"?_pragma=journal_mode(WAL)&_pragma=busy_timeout(5000)&_pragma=foreign_keys(1)&_pragma=synchronous(NORMAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, err
	}
	// One connection: SQLite serialises writes anyway, and this keeps it simple and safe.
	db.SetMaxOpenConns(1)
	if _, err := db.Exec(schema); err != nil {
		db.Close()
		return nil, fmt.Errorf("migrate: %w", err)
	}
	return &Store{db: db, blobDir: blobDir}, nil
}

func (s *Store) Close() error { return s.db.Close() }

func now() int64 { return time.Now().UnixMilli() }

func newID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return hex.EncodeToString(b)
}

func newToken() (token string, hash []byte) {
	b := make([]byte, 32)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	token = base64.RawURLEncoding.EncodeToString(b)
	return token, hashToken(token)
}

func hashToken(token string) []byte {
	h := sha256.Sum256([]byte(token))
	return h[:]
}

func isUniqueViolation(err error) bool {
	return err != nil && strings.Contains(err.Error(), "UNIQUE constraint failed")
}

// --- users ---

func (s *Store) CreateUser(ctx context.Context, username string, boxKey, signKey []byte) (User, string, error) {
	token, hash := newToken()
	u := User{ID: newID(), Username: username, BoxKey: boxKey, SignKey: signKey, CreatedAt: now()}
	_, err := s.db.ExecContext(ctx,
		`INSERT INTO users (id, username, box_key, sign_key, token_hash, created_at) VALUES (?, ?, ?, ?, ?, ?)`,
		u.ID, u.Username, u.BoxKey, u.SignKey, hash, u.CreatedAt)
	if isUniqueViolation(err) {
		return User{}, "", errConflict
	}
	return u, token, err
}

const userColumns = `id, username, box_key, sign_key, push_endpoint, created_at`

func scanUser(row interface{ Scan(...any) error }) (User, error) {
	var u User
	err := row.Scan(&u.ID, &u.Username, &u.BoxKey, &u.SignKey, &u.PushEndpoint, &u.CreatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return User{}, errNotFound
	}
	return u, err
}

func (s *Store) UserByToken(ctx context.Context, token string) (User, error) {
	return scanUser(s.db.QueryRowContext(ctx, `SELECT `+userColumns+` FROM users WHERE token_hash = ?`, hashToken(token)))
}

func (s *Store) UserByID(ctx context.Context, id string) (User, error) {
	return scanUser(s.db.QueryRowContext(ctx, `SELECT `+userColumns+` FROM users WHERE id = ?`, id))
}

func (s *Store) UserByUsername(ctx context.Context, username string) (User, error) {
	return scanUser(s.db.QueryRowContext(ctx, `SELECT `+userColumns+` FROM users WHERE username = ?`, username))
}

func (s *Store) SetPushEndpoint(ctx context.Context, userID, endpoint string) error {
	_, err := s.db.ExecContext(ctx, `UPDATE users SET push_endpoint = ? WHERE id = ?`, endpoint, userID)
	return err
}

// ClearPushEndpoint removes the endpoint only if it is still the given one (the push service
// told us it is gone, but the app may have registered a new one in the meantime).
func (s *Store) ClearPushEndpoint(ctx context.Context, userID, endpoint string) error {
	_, err := s.db.ExecContext(ctx, `UPDATE users SET push_endpoint = '' WHERE id = ? AND push_endpoint = ?`, userID, endpoint)
	return err
}

// DeleteUser removes the account and everything that belongs to it, including blob files.
func (s *Store) DeleteUser(ctx context.Context, userID string) error {
	rows, err := s.db.QueryContext(ctx, `SELECT id FROM blobs WHERE owner_id = ?`, userID)
	if err != nil {
		return err
	}
	var blobIDs []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return err
		}
		blobIDs = append(blobIDs, id)
	}
	rows.Close()
	if _, err := s.db.ExecContext(ctx, `DELETE FROM users WHERE id = ?`, userID); err != nil {
		return err
	}
	s.removeBlobFiles(blobIDs)
	return nil
}

// --- friends ---

func (s *Store) AreFriends(ctx context.Context, a, b string) (bool, error) {
	var n int
	err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM friendships WHERE user_id = ? AND friend_id = ?`, a, b).Scan(&n)
	return n > 0, err
}

// RequestFriend creates a request from -> to. If "to" already asked "from", both become friends
// right away and accepted is true.
func (s *Store) RequestFriend(ctx context.Context, from, to string) (id string, accepted bool, err error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return "", false, err
	}
	defer tx.Rollback()

	var n int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM friendships WHERE user_id = ? AND friend_id = ?`, from, to).Scan(&n); err != nil {
		return "", false, err
	}
	if n > 0 {
		return "", false, errAlreadyFriends
	}
	var reverseID string
	err = tx.QueryRowContext(ctx, `SELECT id FROM friend_requests WHERE from_id = ? AND to_id = ?`, to, from).Scan(&reverseID)
	if err == nil {
		if err := befriend(ctx, tx, from, to); err != nil {
			return "", false, err
		}
		return reverseID, true, tx.Commit()
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return "", false, err
	}
	id = newID()
	if _, err := tx.ExecContext(ctx, `INSERT INTO friend_requests (id, from_id, to_id, created_at) VALUES (?, ?, ?, ?)
		ON CONFLICT (from_id, to_id) DO NOTHING`, id, from, to, now()); err != nil {
		return "", false, err
	}
	if err := tx.QueryRowContext(ctx, `SELECT id FROM friend_requests WHERE from_id = ? AND to_id = ?`, from, to).Scan(&id); err != nil {
		return "", false, err
	}
	return id, false, tx.Commit()
}

func befriend(ctx context.Context, tx *sql.Tx, a, b string) error {
	t := now()
	if _, err := tx.ExecContext(ctx, `INSERT OR IGNORE INTO friendships (user_id, friend_id, created_at) VALUES (?, ?, ?), (?, ?, ?)`,
		a, b, t, b, a, t); err != nil {
		return err
	}
	_, err := tx.ExecContext(ctx, `DELETE FROM friend_requests WHERE (from_id = ? AND to_id = ?) OR (from_id = ? AND to_id = ?)`, a, b, b, a)
	return err
}

// AcceptRequest accepts a request addressed to userID and returns the requester's ID.
func (s *Store) AcceptRequest(ctx context.Context, userID, requestID string) (string, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	var from string
	err = tx.QueryRowContext(ctx, `SELECT from_id FROM friend_requests WHERE id = ? AND to_id = ?`, requestID, userID).Scan(&from)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errNotFound
	}
	if err != nil {
		return "", err
	}
	if err := befriend(ctx, tx, userID, from); err != nil {
		return "", err
	}
	return from, tx.Commit()
}

// DeleteRequest declines (as recipient) or cancels (as sender) a request. Returns the other user.
func (s *Store) DeleteRequest(ctx context.Context, userID, requestID string) (string, error) {
	var from, to string
	err := s.db.QueryRowContext(ctx, `SELECT from_id, to_id FROM friend_requests WHERE id = ? AND (from_id = ? OR to_id = ?)`,
		requestID, userID, userID).Scan(&from, &to)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errNotFound
	}
	if err != nil {
		return "", err
	}
	if _, err := s.db.ExecContext(ctx, `DELETE FROM friend_requests WHERE id = ?`, requestID); err != nil {
		return "", err
	}
	if from == userID {
		return to, nil
	}
	return from, nil
}

func (s *Store) RemoveFriend(ctx context.Context, userID, friendID string) error {
	res, err := s.db.ExecContext(ctx, `DELETE FROM friendships WHERE (user_id = ? AND friend_id = ?) OR (user_id = ? AND friend_id = ?)`,
		userID, friendID, friendID, userID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return errNotFound
	}
	return nil
}

func (s *Store) Friends(ctx context.Context, userID string) (friends []Friend, incoming, outgoing []FriendRequest, err error) {
	rows, err := s.db.QueryContext(ctx, `SELECT u.id, u.username, u.box_key, u.sign_key, u.push_endpoint, u.created_at, f.created_at
		FROM friendships f JOIN users u ON u.id = f.friend_id WHERE f.user_id = ? ORDER BY u.username`, userID)
	if err != nil {
		return nil, nil, nil, err
	}
	for rows.Next() {
		var f Friend
		if err := rows.Scan(&f.ID, &f.Username, &f.BoxKey, &f.SignKey, &f.PushEndpoint, &f.CreatedAt, &f.Since); err != nil {
			rows.Close()
			return nil, nil, nil, err
		}
		friends = append(friends, f)
	}
	rows.Close()

	load := func(query string) ([]FriendRequest, error) {
		rows, err := s.db.QueryContext(ctx, query, userID)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		var out []FriendRequest
		for rows.Next() {
			var r FriendRequest
			if err := rows.Scan(&r.ID, &r.CreatedAt, &r.Other.ID, &r.Other.Username, &r.Other.BoxKey, &r.Other.SignKey,
				&r.Other.PushEndpoint, &r.Other.CreatedAt); err != nil {
				return nil, err
			}
			out = append(out, r)
		}
		return out, rows.Err()
	}
	incoming, err = load(`SELECT r.id, r.created_at, u.id, u.username, u.box_key, u.sign_key, u.push_endpoint, u.created_at
		FROM friend_requests r JOIN users u ON u.id = r.from_id WHERE r.to_id = ? ORDER BY r.created_at`)
	if err != nil {
		return nil, nil, nil, err
	}
	outgoing, err = load(`SELECT r.id, r.created_at, u.id, u.username, u.box_key, u.sign_key, u.push_endpoint, u.created_at
		FROM friend_requests r JOIN users u ON u.id = r.to_id WHERE r.from_id = ? ORDER BY r.created_at`)
	return friends, incoming, outgoing, err
}

// --- blobs ---

func (s *Store) blobPath(id string) string { return filepath.Join(s.blobDir, id) }

// SaveBlob streams an (already encrypted) upload to disk.
func (s *Store) SaveBlob(ctx context.Context, ownerID string, body io.Reader) (string, int64, error) {
	tmp, err := os.CreateTemp(s.blobDir, "upload-*")
	if err != nil {
		return "", 0, err
	}
	size, err := io.Copy(tmp, body)
	if closeErr := tmp.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		os.Remove(tmp.Name())
		return "", 0, err
	}
	id := newID()
	if err := os.Rename(tmp.Name(), s.blobPath(id)); err != nil {
		os.Remove(tmp.Name())
		return "", 0, err
	}
	if _, err := s.db.ExecContext(ctx, `INSERT INTO blobs (id, owner_id, size, created_at) VALUES (?, ?, ?, ?)`,
		id, ownerID, size, now()); err != nil {
		os.Remove(s.blobPath(id))
		return "", 0, err
	}
	return id, size, nil
}

// OpenBlobFor opens a blob only for a user who has a pending message that references it.
func (s *Store) OpenBlobFor(ctx context.Context, userID, blobID string) (*os.File, error) {
	var n int
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM messages WHERE recipient_id = ? AND blob_id = ?`,
		userID, blobID).Scan(&n); err != nil {
		return nil, err
	}
	if n == 0 {
		return nil, errNotFound
	}
	f, err := os.Open(s.blobPath(blobID))
	if errors.Is(err, os.ErrNotExist) {
		return nil, errNotFound
	}
	return f, err
}

func (s *Store) removeBlobFiles(ids []string) {
	for _, id := range ids {
		os.Remove(s.blobPath(id))
	}
}

// --- messages ---

// CreateMessages stores one envelope per recipient. All recipients must be friends of the
// sender. A blob can be attached exactly once (to all recipients of one send).
func (s *Store) CreateMessages(ctx context.Context, senderID, blobID string, recipients []Recipient) ([]string, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()

	var blobRef any
	if blobID != "" {
		res, err := tx.ExecContext(ctx, `UPDATE blobs SET attached = 1 WHERE id = ? AND owner_id = ? AND attached = 0`, blobID, senderID)
		if err != nil {
			return nil, err
		}
		if n, _ := res.RowsAffected(); n == 0 {
			return nil, errConflict
		}
		blobRef = blobID
	}
	t := now()
	ids := make([]string, 0, len(recipients))
	for _, r := range recipients {
		var n int
		if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM friendships WHERE user_id = ? AND friend_id = ?`,
			senderID, r.UserID).Scan(&n); err != nil {
			return nil, err
		}
		if n == 0 {
			return nil, errForbidden
		}
		id := newID()
		if _, err := tx.ExecContext(ctx, `INSERT INTO messages (id, sender_id, recipient_id, envelope, blob_id, created_at)
			VALUES (?, ?, ?, ?, ?, ?)`, id, senderID, r.UserID, r.Envelope, blobRef, t); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, tx.Commit()
}

func (s *Store) Inbox(ctx context.Context, userID string, limit int) ([]Message, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT m.id, m.sender_id, m.envelope, COALESCE(m.blob_id, ''), COALESCE(b.size, 0), m.created_at
		FROM messages m LEFT JOIN blobs b ON b.id = m.blob_id
		WHERE m.recipient_id = ? ORDER BY m.created_at, m.id LIMIT ?`, userID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Message
	for rows.Next() {
		var m Message
		if err := rows.Scan(&m.ID, &m.SenderID, &m.Envelope, &m.BlobID, &m.BlobSize, &m.CreatedAt); err != nil {
			return nil, err
		}
		out = append(out, m)
	}
	return out, rows.Err()
}

// Ack deletes delivered messages right away, and any blob that nobody needs anymore.
func (s *Store) Ack(ctx context.Context, userID string, ids []string) error {
	if len(ids) == 0 {
		return nil
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	for _, id := range ids {
		if _, err := tx.ExecContext(ctx, `DELETE FROM messages WHERE id = ? AND recipient_id = ?`, id, userID); err != nil {
			return err
		}
	}
	orphans, err := deleteUnusedBlobs(ctx, tx, `attached = 1`)
	if err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.removeBlobFiles(orphans)
	return nil
}

// deleteUnusedBlobs removes blob rows that match the condition and have no pending message.
func deleteUnusedBlobs(ctx context.Context, tx *sql.Tx, condition string, args ...any) ([]string, error) {
	rows, err := tx.QueryContext(ctx, `SELECT id FROM blobs b WHERE `+condition+
		` AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.blob_id = b.id)`, args...)
	if err != nil {
		return nil, err
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return nil, err
		}
		ids = append(ids, id)
	}
	rows.Close()
	for _, id := range ids {
		if _, err := tx.ExecContext(ctx, `DELETE FROM blobs WHERE id = ?`, id); err != nil {
			return nil, err
		}
	}
	return ids, nil
}

// Cleanup enforces retention: undelivered messages expire, unused uploads and stray files go.
func (s *Store) Cleanup(ctx context.Context, retention time.Duration) (expired int64, err error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	cutoff := now() - retention.Milliseconds()
	res, err := tx.ExecContext(ctx, `DELETE FROM messages WHERE created_at < ?`, cutoff)
	if err != nil {
		return 0, err
	}
	expired, _ = res.RowsAffected()
	uploadCutoff := now() - time.Hour.Milliseconds()
	orphans, err := deleteUnusedBlobs(ctx, tx, `(attached = 1 OR created_at < ?)`, uploadCutoff)
	if err != nil {
		return 0, err
	}
	requestCutoff := now() - (30 * 24 * time.Hour).Milliseconds()
	if _, err := tx.ExecContext(ctx, `DELETE FROM friend_requests WHERE created_at < ?`, requestCutoff); err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	s.removeBlobFiles(orphans)
	s.removeStrayFiles(ctx)
	return expired, nil
}

// removeStrayFiles deletes files in the blob directory that have no database row, e.g. after a
// crash during upload. Recent files are left alone because an upload may be in progress.
func (s *Store) removeStrayFiles(ctx context.Context) {
	entries, err := os.ReadDir(s.blobDir)
	if err != nil {
		return
	}
	for _, e := range entries {
		info, err := e.Info()
		if err != nil || time.Since(info.ModTime()) < time.Hour {
			continue
		}
		var n int
		if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM blobs WHERE id = ?`, e.Name()).Scan(&n); err == nil && n == 0 {
			os.Remove(filepath.Join(s.blobDir, e.Name()))
		}
	}
}
