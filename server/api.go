package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

type Config struct {
	Listen           string
	DataDir          string
	InviteCode       string
	OpenRegistration bool
	Retention        time.Duration
	MaxBlobBytes     int64
	PushAllowPrivate bool
	PushAllowHTTP    bool
	PushInternal     map[string]*url.URL
}

type Server struct {
	cfg    Config
	store  *Store
	hub    *Hub
	pusher *Pusher
	log    *slog.Logger

	registerMu       sync.Mutex
	registerAttempts []time.Time
}

const (
	maxKeyBytes      = 4096
	maxEnvelopeBytes = 64 * 1024
	maxRecipients    = 50
	maxInbox         = 200
)

var usernamePattern = regexp.MustCompile(`^[a-z0-9_.]{3,24}$`)

func NewServer(cfg Config, store *Store, log *slog.Logger) *Server {
	s := &Server{cfg: cfg, store: store, hub: NewHub(), log: log}
	s.pusher = NewPusher(cfg.PushAllowPrivate, cfg.PushAllowHTTP, log)
	s.pusher.SetInternal(cfg.PushInternal)
	s.pusher.onGone = func(userID, endpoint string) {
		_ = store.ClearPushEndpoint(context.Background(), userID, endpoint)
	}
	return s
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok\n")) })
	mux.HandleFunc("GET /v1/info", s.handleInfo)
	mux.HandleFunc("POST /v1/register", s.handleRegister)
	mux.Handle("GET /v1/me", s.auth(s.handleMe))
	mux.Handle("DELETE /v1/me", s.auth(s.handleDeleteMe))
	mux.Handle("PUT /v1/me/push", s.auth(s.handleSetPush))
	mux.Handle("GET /v1/users/{username}", s.auth(s.handleGetUser))
	mux.Handle("GET /v1/friends", s.auth(s.handleFriends))
	mux.Handle("POST /v1/friends/requests", s.auth(s.handleFriendRequest))
	mux.Handle("POST /v1/friends/requests/{id}/accept", s.auth(s.handleAcceptRequest))
	mux.Handle("DELETE /v1/friends/requests/{id}", s.auth(s.handleDeleteRequest))
	mux.Handle("DELETE /v1/friends/{id}", s.auth(s.handleRemoveFriend))
	mux.Handle("POST /v1/blobs", s.auth(s.handleUploadBlob))
	mux.Handle("GET /v1/blobs/{id}", s.auth(s.handleDownloadBlob))
	mux.Handle("POST /v1/messages", s.auth(s.handleSend))
	mux.Handle("GET /v1/inbox", s.auth(s.handleInbox))
	mux.Handle("POST /v1/inbox/ack", s.auth(s.handleAck))
	mux.Handle("GET /v1/events", s.auth(s.handleEvents))
	return s.logRequests(mux)
}

// --- plumbing ---

type ctxKey struct{}

type authedHandler func(w http.ResponseWriter, r *http.Request, u User)

func (s *Server) auth(h authedHandler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok || token == "" {
			writeError(w, http.StatusUnauthorized, "unauthorized", "Anmeldung fehlt")
			return
		}
		u, err := s.store.UserByToken(r.Context(), token)
		if err != nil {
			writeError(w, http.StatusUnauthorized, "unauthorized", "Unbekanntes Konto")
			return
		}
		h(w, r, u)
	})
}

type statusRecorder struct {
	http.ResponseWriter
	status int
}

func (r *statusRecorder) WriteHeader(code int) {
	r.status = code
	r.ResponseWriter.WriteHeader(code)
}

func (r *statusRecorder) Flush() {
	if f, ok := r.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (r *statusRecorder) Unwrap() http.ResponseWriter { return r.ResponseWriter }

// logRequests logs the route pattern (never IDs, usernames or IPs) with status and duration.
func (s *Server) logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(rec, r)
		if r.URL.Path == "/healthz" && rec.status == http.StatusOK {
			return // Docker's health check every 30 s is just noise
		}
		pattern := r.Pattern
		if pattern == "" {
			pattern = r.Method + " (unmatched)"
		}
		s.log.Info("request", "route", pattern, "status", rec.status, "ms", time.Since(start).Milliseconds())
	})
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

func writeError(w http.ResponseWriter, status int, code, message string) {
	writeJSON(w, status, map[string]string{"error": code, "message": message})
}

func (s *Server) internalError(w http.ResponseWriter, err error) {
	s.log.Error("internal error", "err", err)
	writeError(w, http.StatusInternalServerError, "internal", "Serverfehler")
}

func readJSON(w http.ResponseWriter, r *http.Request, limit int64, v any) bool {
	r.Body = http.MaxBytesReader(w, r.Body, limit)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		writeError(w, http.StatusBadRequest, "bad_request", "Ungültige Anfrage: "+err.Error())
		return false
	}
	return true
}

type publicUser struct {
	UserID   string `json:"userId"`
	Username string `json:"username"`
	BoxKey   []byte `json:"boxKey"`
	SignKey  []byte `json:"signKey"`
}

func toPublic(u User) publicUser {
	return publicUser{UserID: u.ID, Username: u.Username, BoxKey: u.BoxKey, SignKey: u.SignKey}
}

// --- accounts ---

func (s *Server) handleInfo(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"name":           "snapcrack",
		"api":            1,
		"inviteRequired": !s.cfg.OpenRegistration,
		"retentionHours": int(s.cfg.Retention.Hours()),
		"maxBlobBytes":   s.cfg.MaxBlobBytes,
	})
}

// allowRegisterAttempt is a small global brake against guessing the invite code.
func (s *Server) allowRegisterAttempt() bool {
	s.registerMu.Lock()
	defer s.registerMu.Unlock()
	cutoff := time.Now().Add(-time.Minute)
	kept := s.registerAttempts[:0]
	for _, t := range s.registerAttempts {
		if t.After(cutoff) {
			kept = append(kept, t)
		}
	}
	s.registerAttempts = kept
	if len(kept) >= 10 {
		return false
	}
	s.registerAttempts = append(s.registerAttempts, time.Now())
	return true
}

func (s *Server) handleRegister(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Username   string `json:"username"`
		InviteCode string `json:"inviteCode"`
		BoxKey     []byte `json:"boxKey"`
		SignKey    []byte `json:"signKey"`
	}
	if !readJSON(w, r, 64*1024, &req) {
		return
	}
	if !s.allowRegisterAttempt() {
		writeError(w, http.StatusTooManyRequests, "rate_limited", "Zu viele Versuche, bitte kurz warten")
		return
	}
	if !s.cfg.OpenRegistration &&
		subtle.ConstantTimeCompare([]byte(req.InviteCode), []byte(s.cfg.InviteCode)) != 1 {
		writeError(w, http.StatusForbidden, "invalid_invite", "Einladungscode stimmt nicht")
		return
	}
	username := strings.ToLower(strings.TrimSpace(req.Username))
	if !usernamePattern.MatchString(username) {
		writeError(w, http.StatusBadRequest, "invalid_username", "Benutzername: 3–24 Zeichen, nur a–z, 0–9, _ und .")
		return
	}
	if len(req.BoxKey) == 0 || len(req.SignKey) == 0 || len(req.BoxKey) > maxKeyBytes || len(req.SignKey) > maxKeyBytes {
		writeError(w, http.StatusBadRequest, "invalid_keys", "Schlüssel fehlen oder sind ungültig")
		return
	}
	u, token, err := s.store.CreateUser(r.Context(), username, req.BoxKey, req.SignKey)
	if errors.Is(err, errConflict) {
		writeError(w, http.StatusConflict, "username_taken", "Benutzername ist schon vergeben")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{"userId": u.ID, "username": u.Username, "token": token})
}

func (s *Server) handleMe(w http.ResponseWriter, r *http.Request, u User) {
	writeJSON(w, http.StatusOK, map[string]any{
		"userId":   u.ID,
		"username": u.Username,
		"hasPush":  u.PushEndpoint != "",
	})
}

func (s *Server) handleDeleteMe(w http.ResponseWriter, r *http.Request, u User) {
	friends, _, _, _ := s.store.Friends(r.Context(), u.ID)
	if err := s.store.DeleteUser(r.Context(), u.ID); err != nil {
		s.internalError(w, err)
		return
	}
	for _, f := range friends {
		s.notify(f.User, "friends")
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleSetPush(w http.ResponseWriter, r *http.Request, u User) {
	var req struct {
		Endpoint string `json:"endpoint"`
	}
	if !readJSON(w, r, 8*1024, &req) {
		return
	}
	if err := s.pusher.ValidateEndpoint(req.Endpoint); err != nil {
		writeError(w, http.StatusBadRequest, "invalid_endpoint", err.Error())
		return
	}
	if err := s.store.SetPushEndpoint(r.Context(), u.ID, req.Endpoint); err != nil {
		s.internalError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleGetUser(w http.ResponseWriter, r *http.Request, _ User) {
	other, err := s.store.UserByUsername(r.Context(), strings.ToLower(r.PathValue("username")))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Benutzer nicht gefunden")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, toPublic(other))
}

// --- friends ---

type requestJSON struct {
	ID        string     `json:"id"`
	User      publicUser `json:"user"`
	CreatedAt int64      `json:"createdAt"`
}

func (s *Server) handleFriends(w http.ResponseWriter, r *http.Request, u User) {
	friends, incoming, outgoing, err := s.store.Friends(r.Context(), u.ID)
	if err != nil {
		s.internalError(w, err)
		return
	}
	type friendJSON struct {
		publicUser
		Since int64 `json:"since"`
	}
	resp := struct {
		Friends  []friendJSON  `json:"friends"`
		Incoming []requestJSON `json:"incoming"`
		Outgoing []requestJSON `json:"outgoing"`
	}{Friends: []friendJSON{}, Incoming: []requestJSON{}, Outgoing: []requestJSON{}}
	for _, f := range friends {
		resp.Friends = append(resp.Friends, friendJSON{toPublic(f.User), f.Since})
	}
	for _, q := range incoming {
		resp.Incoming = append(resp.Incoming, requestJSON{q.ID, toPublic(q.Other), q.CreatedAt})
	}
	for _, q := range outgoing {
		resp.Outgoing = append(resp.Outgoing, requestJSON{q.ID, toPublic(q.Other), q.CreatedAt})
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleFriendRequest(w http.ResponseWriter, r *http.Request, u User) {
	var req struct {
		Username string `json:"username"`
	}
	if !readJSON(w, r, 4*1024, &req) {
		return
	}
	target, err := s.store.UserByUsername(r.Context(), strings.ToLower(strings.TrimSpace(req.Username)))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Benutzer nicht gefunden")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	if target.ID == u.ID {
		writeError(w, http.StatusBadRequest, "self", "Du kannst dich nicht selbst hinzufügen")
		return
	}
	id, accepted, err := s.store.RequestFriend(r.Context(), u.ID, target.ID)
	if errors.Is(err, errAlreadyFriends) {
		writeError(w, http.StatusConflict, "already_friends", "Ihr seid schon befreundet")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	s.notify(target, "friends")
	if accepted {
		writeJSON(w, http.StatusOK, map[string]string{"status": "accepted", "id": id})
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{"status": "requested", "id": id})
}

func (s *Server) handleAcceptRequest(w http.ResponseWriter, r *http.Request, u User) {
	from, err := s.store.AcceptRequest(r.Context(), u.ID, r.PathValue("id"))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Anfrage nicht gefunden")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	s.notifyID(r.Context(), from, "friends")
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleDeleteRequest(w http.ResponseWriter, r *http.Request, u User) {
	other, err := s.store.DeleteRequest(r.Context(), u.ID, r.PathValue("id"))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Anfrage nicht gefunden")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	s.hub.Notify(other, "friends")
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) handleRemoveFriend(w http.ResponseWriter, r *http.Request, u User) {
	friendID := r.PathValue("id")
	if err := s.store.RemoveFriend(r.Context(), u.ID, friendID); errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Nicht befreundet")
		return
	} else if err != nil {
		s.internalError(w, err)
		return
	}
	s.hub.Notify(friendID, "friends")
	w.WriteHeader(http.StatusNoContent)
}

// --- messages ---

func (s *Server) handleUploadBlob(w http.ResponseWriter, r *http.Request, u User) {
	if r.ContentLength > s.cfg.MaxBlobBytes {
		writeError(w, http.StatusRequestEntityTooLarge, "too_large", "Datei ist zu groß")
		return
	}
	body := http.MaxBytesReader(w, r.Body, s.cfg.MaxBlobBytes)
	id, size, err := s.store.SaveBlob(r.Context(), u.ID, body)
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "too_large", "Datei ist zu groß")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{"blobId": id, "size": size})
}

func (s *Server) handleDownloadBlob(w http.ResponseWriter, r *http.Request, u User) {
	f, err := s.store.OpenBlobFor(r.Context(), u.ID, r.PathValue("id"))
	if errors.Is(err, errNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "Datei nicht (mehr) vorhanden")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		s.internalError(w, err)
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	http.ServeContent(w, r, "", info.ModTime(), f)
}

func (s *Server) handleSend(w http.ResponseWriter, r *http.Request, u User) {
	var req struct {
		BlobID     string `json:"blobId"`
		Recipients []struct {
			UserID   string `json:"userId"`
			Envelope []byte `json:"envelope"`
		} `json:"recipients"`
	}
	if !readJSON(w, r, 8*1024*1024, &req) {
		return
	}
	if len(req.Recipients) == 0 || len(req.Recipients) > maxRecipients {
		writeError(w, http.StatusBadRequest, "recipients", fmt.Sprintf("1 bis %d Empfänger", maxRecipients))
		return
	}
	recipients := make([]Recipient, 0, len(req.Recipients))
	seen := map[string]bool{}
	for _, rc := range req.Recipients {
		if len(rc.Envelope) == 0 || len(rc.Envelope) > maxEnvelopeBytes {
			writeError(w, http.StatusBadRequest, "envelope", "Nachricht fehlt oder ist zu groß")
			return
		}
		if seen[rc.UserID] {
			writeError(w, http.StatusBadRequest, "recipients", "Empfänger doppelt")
			return
		}
		seen[rc.UserID] = true
		recipients = append(recipients, Recipient{UserID: rc.UserID, Envelope: rc.Envelope})
	}
	ids, err := s.store.CreateMessages(r.Context(), u.ID, req.BlobID, recipients)
	switch {
	case errors.Is(err, errForbidden):
		writeError(w, http.StatusForbidden, "not_friends", "Nur an Freunde möglich")
		return
	case errors.Is(err, errConflict):
		writeError(w, http.StatusConflict, "blob", "Datei unbekannt oder schon verschickt")
		return
	case err != nil:
		s.internalError(w, err)
		return
	}
	for _, rc := range recipients {
		s.notifyID(r.Context(), rc.UserID, "inbox")
	}
	writeJSON(w, http.StatusCreated, map[string]any{"messageIds": ids})
}

func (s *Server) handleInbox(w http.ResponseWriter, r *http.Request, u User) {
	msgs, err := s.store.Inbox(r.Context(), u.ID, maxInbox)
	if err != nil {
		s.internalError(w, err)
		return
	}
	type messageJSON struct {
		ID        string `json:"id"`
		SenderID  string `json:"senderId"`
		Envelope  []byte `json:"envelope"`
		BlobID    string `json:"blobId,omitempty"`
		BlobSize  int64  `json:"blobSize,omitempty"`
		CreatedAt int64  `json:"createdAt"`
	}
	out := make([]messageJSON, 0, len(msgs))
	for _, m := range msgs {
		out = append(out, messageJSON{m.ID, m.SenderID, m.Envelope, m.BlobID, m.BlobSize, m.CreatedAt})
	}
	writeJSON(w, http.StatusOK, map[string]any{"messages": out})
}

func (s *Server) handleAck(w http.ResponseWriter, r *http.Request, u User) {
	var req struct {
		IDs []string `json:"ids"`
	}
	if !readJSON(w, r, 256*1024, &req) {
		return
	}
	if len(req.IDs) > 1000 {
		writeError(w, http.StatusBadRequest, "too_many", "Zu viele IDs")
		return
	}
	if err := s.store.Ack(r.Context(), u.ID, req.IDs); err != nil {
		s.internalError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

// handleEvents keeps a server-sent-events stream open while the app is in the foreground.
func (s *Server) handleEvents(w http.ResponseWriter, r *http.Request, u User) {
	rc := http.NewResponseController(w)
	w.Header().Set("Content-Type", "text/event-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Accel-Buffering", "no")
	ch := s.hub.Subscribe(u.ID)
	defer s.hub.Unsubscribe(u.ID, ch)

	write := func(text string) bool {
		if _, err := fmt.Fprint(w, text); err != nil {
			return false
		}
		return rc.Flush() == nil
	}
	if !write(": connected\n\n") {
		return
	}
	ping := time.NewTicker(25 * time.Second)
	defer ping.Stop()
	for {
		select {
		case <-r.Context().Done():
			return
		case kind := <-ch:
			if !write("event: " + kind + "\ndata: {}\n\n") {
				return
			}
		case <-ping.C:
			if !write(": ping\n\n") {
				return
			}
		}
	}
}

func (s *Server) notify(u User, kind string) {
	s.hub.Notify(u.ID, kind)
	s.pusher.Notify(u.ID, u.PushEndpoint, kind)
}

func (s *Server) notifyID(ctx context.Context, userID, kind string) {
	u, err := s.store.UserByID(ctx, userID)
	if err != nil {
		s.hub.Notify(userID, kind)
		return
	}
	s.notify(u, kind)
}
