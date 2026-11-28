package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const testInvite = "test-invite-123"

type env struct {
	t     *testing.T
	srv   *Server
	http  *httptest.Server
	store *Store
	dir   string
}

func newEnv(t *testing.T) *env {
	t.Helper()
	dir := t.TempDir()
	store, err := OpenStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	cfg := Config{
		InviteCode:       testInvite,
		Retention:        time.Hour,
		MaxBlobBytes:     1 << 20,
		PushAllowPrivate: true,
		PushAllowHTTP:    true,
	}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	srv := NewServer(cfg, store, log)
	hs := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		hs.Close()
		srv.pusher.Wait()
		store.Close()
	})
	return &env{t: t, srv: srv, http: hs, store: store, dir: dir}
}

type client struct {
	e      *env
	token  string
	userID string
	name   string
}

func (e *env) do(token, method, path string, body any) (*http.Response, []byte) {
	e.t.Helper()
	var reader io.Reader
	switch b := body.(type) {
	case nil:
	case []byte:
		reader = bytes.NewReader(b)
	default:
		data, err := json.Marshal(b)
		if err != nil {
			e.t.Fatal(err)
		}
		reader = bytes.NewReader(data)
	}
	req, err := http.NewRequest(method, e.http.URL+path, reader)
	if err != nil {
		e.t.Fatal(err)
	}
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		e.t.Fatal(err)
	}
	defer resp.Body.Close()
	data, _ := io.ReadAll(resp.Body)
	return resp, data
}

func (e *env) register(name string) *client {
	e.t.Helper()
	resp, data := e.do("", "POST", "/v1/register", map[string]any{
		"username": name, "inviteCode": testInvite, "boxKey": []byte("box-" + name), "signKey": []byte("sign-" + name),
	})
	if resp.StatusCode != http.StatusCreated {
		e.t.Fatalf("register %s: %d %s", name, resp.StatusCode, data)
	}
	var out struct{ UserID, Username, Token string }
	mustJSON(e.t, data, &out)
	return &client{e: e, token: out.Token, userID: out.UserID, name: name}
}

func (c *client) call(method, path string, body any, wantStatus int) []byte {
	c.e.t.Helper()
	resp, data := c.e.do(c.token, method, path, body)
	if resp.StatusCode != wantStatus {
		c.e.t.Fatalf("%s %s: got %d, want %d: %s", method, path, resp.StatusCode, wantStatus, data)
	}
	return data
}

func mustJSON(t *testing.T, data []byte, v any) {
	t.Helper()
	if err := json.Unmarshal(data, v); err != nil {
		t.Fatalf("decode %s: %v", data, err)
	}
}

func befriendClients(t *testing.T, a, b *client) {
	t.Helper()
	data := a.call("POST", "/v1/friends/requests", map[string]string{"username": b.name}, http.StatusCreated)
	var req struct{ ID string }
	mustJSON(t, data, &req)
	b.call("POST", "/v1/friends/requests/"+req.ID+"/accept", nil, http.StatusNoContent)
}

type inbox struct {
	Messages []struct {
		ID        string
		SenderID  string
		Envelope  []byte
		BlobID    string
		BlobSize  int64
		CreatedAt int64
	}
}

func (c *client) inbox() inbox {
	var in inbox
	mustJSON(c.e.t, c.call("GET", "/v1/inbox", nil, http.StatusOK), &in)
	return in
}

func TestRegistration(t *testing.T) {
	e := newEnv(t)
	resp, _ := e.do("", "POST", "/v1/register", map[string]any{
		"username": "anna", "inviteCode": "wrong", "boxKey": []byte("b"), "signKey": []byte("s"),
	})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("wrong invite: got %d", resp.StatusCode)
	}
	resp, _ = e.do("", "POST", "/v1/register", map[string]any{
		"username": "a!", "inviteCode": testInvite, "boxKey": []byte("b"), "signKey": []byte("s"),
	})
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("bad username: got %d", resp.StatusCode)
	}

	anna := e.register("Anna")
	if anna.name != "Anna" {
		t.Fatal("unexpected")
	}
	var me struct{ UserID, Username string }
	mustJSON(t, anna.call("GET", "/v1/me", nil, http.StatusOK), &me)
	if me.Username != "anna" || me.UserID != anna.userID {
		t.Fatalf("me = %+v", me)
	}

	resp, _ = e.do("", "POST", "/v1/register", map[string]any{
		"username": "anna", "inviteCode": testInvite, "boxKey": []byte("b"), "signKey": []byte("s"),
	})
	if resp.StatusCode != http.StatusConflict {
		t.Fatalf("duplicate: got %d", resp.StatusCode)
	}
	if resp, _ := e.do("", "GET", "/v1/me", nil); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("no token: got %d", resp.StatusCode)
	}
	if resp, _ := e.do("nope", "GET", "/v1/me", nil); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("bad token: got %d", resp.StatusCode)
	}
}

func TestFriendFlow(t *testing.T) {
	e := newEnv(t)
	anna, ben := e.register("anna"), e.register("ben")

	data := anna.call("POST", "/v1/friends/requests", map[string]string{"username": "ben"}, http.StatusCreated)
	var req struct{ ID, Status string }
	mustJSON(t, data, &req)

	var benView struct {
		Friends  []publicUser
		Incoming []requestJSON
		Outgoing []requestJSON
	}
	mustJSON(t, ben.call("GET", "/v1/friends", nil, http.StatusOK), &benView)
	if len(benView.Incoming) != 1 || benView.Incoming[0].User.Username != "anna" ||
		string(benView.Incoming[0].User.BoxKey) != "box-anna" {
		t.Fatalf("ben incoming = %+v", benView.Incoming)
	}

	// Only the recipient can accept.
	anna.call("POST", "/v1/friends/requests/"+req.ID+"/accept", nil, http.StatusNotFound)
	ben.call("POST", "/v1/friends/requests/"+req.ID+"/accept", nil, http.StatusNoContent)

	mustJSON(t, anna.call("GET", "/v1/friends", nil, http.StatusOK), &benView)
	if len(benView.Friends) != 1 || benView.Friends[0].Username != "ben" || len(benView.Outgoing) != 0 {
		t.Fatalf("anna friends = %+v", benView)
	}
	anna.call("POST", "/v1/friends/requests", map[string]string{"username": "ben"}, http.StatusConflict)
	anna.call("POST", "/v1/friends/requests", map[string]string{"username": "anna"}, http.StatusBadRequest)
	anna.call("POST", "/v1/friends/requests", map[string]string{"username": "nobody"}, http.StatusNotFound)

	// Mutual requests become a friendship immediately.
	cara := e.register("cara")
	cara.call("POST", "/v1/friends/requests", map[string]string{"username": "ben"}, http.StatusCreated)
	data = ben.call("POST", "/v1/friends/requests", map[string]string{"username": "cara"}, http.StatusOK)
	mustJSON(t, data, &req)
	if req.Status != "accepted" {
		t.Fatalf("mutual request status = %q", req.Status)
	}

	ben.call("DELETE", "/v1/friends/"+cara.userID, nil, http.StatusNoContent)
	ben.call("DELETE", "/v1/friends/"+cara.userID, nil, http.StatusNotFound)
}

func TestSnapIsDeletedAfterAck(t *testing.T) {
	e := newEnv(t)
	anna, ben, cara := e.register("anna"), e.register("ben"), e.register("cara")
	befriendClients(t, anna, ben)

	payload := bytes.Repeat([]byte("encrypted-video-bytes"), 1000)
	var up struct {
		BlobID string
		Size   int64
	}
	mustJSON(t, anna.call("POST", "/v1/blobs", payload, http.StatusCreated), &up)
	if up.Size != int64(len(payload)) {
		t.Fatalf("size = %d", up.Size)
	}

	// Not a friend: rejected, and the blob stays unattached.
	cara.call("POST", "/v1/messages", map[string]any{
		"blobId": "", "recipients": []map[string]any{{"userId": anna.userID, "envelope": []byte("x")}},
	}, http.StatusForbidden)

	anna.call("POST", "/v1/messages", map[string]any{
		"blobId": up.BlobID, "recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("sealed-for-ben")}},
	}, http.StatusCreated)
	// The same file cannot be attached twice.
	anna.call("POST", "/v1/messages", map[string]any{
		"blobId": up.BlobID, "recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("again")}},
	}, http.StatusConflict)

	in := ben.inbox()
	if len(in.Messages) != 1 || string(in.Messages[0].Envelope) != "sealed-for-ben" ||
		in.Messages[0].SenderID != anna.userID || in.Messages[0].BlobSize != int64(len(payload)) {
		t.Fatalf("inbox = %+v", in)
	}
	msg := in.Messages[0]

	cara.call("GET", "/v1/blobs/"+msg.BlobID, nil, http.StatusNotFound)
	anna.call("GET", "/v1/blobs/"+msg.BlobID, nil, http.StatusNotFound)
	if got := ben.call("GET", "/v1/blobs/"+msg.BlobID, nil, http.StatusOK); !bytes.Equal(got, payload) {
		t.Fatal("blob content differs")
	}

	// Acks from someone else do nothing.
	cara.call("POST", "/v1/inbox/ack", map[string]any{"ids": []string{msg.ID}}, http.StatusNoContent)
	if len(ben.inbox().Messages) != 1 {
		t.Fatal("foreign ack deleted the message")
	}

	ben.call("POST", "/v1/inbox/ack", map[string]any{"ids": []string{msg.ID}}, http.StatusNoContent)
	if n := len(ben.inbox().Messages); n != 0 {
		t.Fatalf("inbox after ack has %d messages", n)
	}
	if _, err := os.Stat(filepath.Join(e.dir, "blobs", msg.BlobID)); !os.IsNotExist(err) {
		t.Fatalf("blob file still exists after ack: %v", err)
	}
	ben.call("GET", "/v1/blobs/"+msg.BlobID, nil, http.StatusNotFound)
}

func TestBlobSharedByRecipientsStaysUntilLastAck(t *testing.T) {
	e := newEnv(t)
	anna, ben, cara := e.register("anna"), e.register("ben"), e.register("cara")
	befriendClients(t, anna, ben)
	befriendClients(t, anna, cara)

	var up struct{ BlobID string }
	mustJSON(t, anna.call("POST", "/v1/blobs", []byte("data"), http.StatusCreated), &up)
	anna.call("POST", "/v1/messages", map[string]any{
		"blobId": up.BlobID,
		"recipients": []map[string]any{
			{"userId": ben.userID, "envelope": []byte("for-ben")},
			{"userId": cara.userID, "envelope": []byte("for-cara")},
		},
	}, http.StatusCreated)

	benMsg := ben.inbox().Messages[0]
	ben.call("POST", "/v1/inbox/ack", map[string]any{"ids": []string{benMsg.ID}}, http.StatusNoContent)
	caraMsg := cara.inbox().Messages[0]
	cara.call("GET", "/v1/blobs/"+caraMsg.BlobID, nil, http.StatusOK)
	cara.call("POST", "/v1/inbox/ack", map[string]any{"ids": []string{caraMsg.ID}}, http.StatusNoContent)
	if _, err := os.Stat(filepath.Join(e.dir, "blobs", up.BlobID)); !os.IsNotExist(err) {
		t.Fatal("blob should be gone after the last ack")
	}
}

func TestTooLargeUpload(t *testing.T) {
	e := newEnv(t)
	anna := e.register("anna")
	anna.call("POST", "/v1/blobs", make([]byte, (1<<20)+1), http.StatusRequestEntityTooLarge)
}

func TestRetentionCleanup(t *testing.T) {
	e := newEnv(t)
	anna, ben := e.register("anna"), e.register("ben")
	befriendClients(t, anna, ben)
	var up struct{ BlobID string }
	mustJSON(t, anna.call("POST", "/v1/blobs", []byte("old"), http.StatusCreated), &up)
	anna.call("POST", "/v1/messages", map[string]any{
		"blobId": up.BlobID, "recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("e")}},
	}, http.StatusCreated)
	// An upload that was never sent.
	var stray struct{ BlobID string }
	mustJSON(t, anna.call("POST", "/v1/blobs", []byte("unsent"), http.StatusCreated), &stray)

	twoHoursAgo := time.Now().Add(-2 * time.Hour).UnixMilli()
	if _, err := e.store.db.Exec(`UPDATE messages SET created_at = ?`, twoHoursAgo); err != nil {
		t.Fatal(err)
	}
	if _, err := e.store.db.Exec(`UPDATE blobs SET created_at = ?`, twoHoursAgo); err != nil {
		t.Fatal(err)
	}
	expired, err := e.store.Cleanup(context.Background(), time.Hour)
	if err != nil {
		t.Fatal(err)
	}
	if expired != 1 || len(ben.inbox().Messages) != 0 {
		t.Fatalf("expired = %d", expired)
	}
	for _, id := range []string{up.BlobID, stray.BlobID} {
		if _, err := os.Stat(filepath.Join(e.dir, "blobs", id)); !os.IsNotExist(err) {
			t.Fatalf("blob %s survived cleanup", id)
		}
	}
}

func TestEventsAndPush(t *testing.T) {
	e := newEnv(t)
	anna, ben := e.register("anna"), e.register("ben")
	befriendClients(t, anna, ben)

	var mu sync.Mutex
	var pushes []string
	pushServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		mu.Lock()
		pushes = append(pushes, string(body))
		mu.Unlock()
		w.WriteHeader(http.StatusCreated)
	}))
	defer pushServer.Close()
	ben.call("PUT", "/v1/me/push", map[string]string{"endpoint": pushServer.URL + "/up123"}, http.StatusNoContent)

	req, _ := http.NewRequest("GET", e.http.URL+"/v1/events", nil)
	req.Header.Set("Authorization", "Bearer "+ben.token)
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	resp, err := http.DefaultClient.Do(req.WithContext(ctx))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	reader := bufio.NewReader(resp.Body)
	if line, _ := reader.ReadString('\n'); !strings.HasPrefix(line, ": connected") {
		t.Fatalf("first SSE line = %q", line)
	}

	anna.call("POST", "/v1/messages", map[string]any{
		"recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("hi")}},
	}, http.StatusCreated)

	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			t.Fatalf("SSE read: %v", err)
		}
		if strings.HasPrefix(line, "event: inbox") {
			break
		}
	}
	e.srv.pusher.Wait()
	mu.Lock()
	defer mu.Unlock()
	if len(pushes) != 1 || pushes[0] != `{"t":"inbox"}` {
		t.Fatalf("pushes = %v", pushes)
	}
}

func TestPushEndpointGoneIsCleared(t *testing.T) {
	e := newEnv(t)
	anna, ben := e.register("anna"), e.register("ben")
	befriendClients(t, anna, ben)
	gone := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusGone)
	}))
	defer gone.Close()
	ben.call("PUT", "/v1/me/push", map[string]string{"endpoint": gone.URL}, http.StatusNoContent)
	anna.call("POST", "/v1/messages", map[string]any{
		"recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("hi")}},
	}, http.StatusCreated)
	e.srv.pusher.Wait()
	var me struct{ HasPush bool }
	mustJSON(t, ben.call("GET", "/v1/me", nil, http.StatusOK), &me)
	if me.HasPush {
		t.Fatal("endpoint should have been removed")
	}
}

func TestPushEndpointValidation(t *testing.T) {
	p := NewPusher(false, false, slog.New(slog.NewTextHandler(io.Discard, nil)))
	for _, bad := range []string{"http://ntfy.sh/up1", "ftp://x/y", "https://user:pw@ntfy.sh/up", "not a url"} {
		if p.ValidateEndpoint(bad) == nil {
			t.Errorf("%q should be rejected", bad)
		}
	}
	if err := p.ValidateEndpoint("https://ntfy.sh/upAbC?up=1"); err != nil {
		t.Errorf("valid endpoint rejected: %v", err)
	}
	// The dialer refuses private addresses even if the URL looks fine.
	if err := p.send("https://127.0.0.1:9/up", "inbox"); err == nil || !strings.Contains(err.Error(), "not allowed") {
		t.Errorf("private address not blocked: %v", err)
	}
}

func TestDeleteAccount(t *testing.T) {
	e := newEnv(t)
	anna, ben := e.register("anna"), e.register("ben")
	befriendClients(t, anna, ben)
	var up struct{ BlobID string }
	mustJSON(t, anna.call("POST", "/v1/blobs", []byte("data"), http.StatusCreated), &up)
	anna.call("POST", "/v1/messages", map[string]any{
		"blobId": up.BlobID, "recipients": []map[string]any{{"userId": ben.userID, "envelope": []byte("e")}},
	}, http.StatusCreated)

	anna.call("DELETE", "/v1/me", nil, http.StatusNoContent)
	anna.call("GET", "/v1/me", nil, http.StatusUnauthorized)
	if n := len(ben.inbox().Messages); n != 0 {
		t.Fatalf("messages from deleted account remain: %d", n)
	}
	if _, err := os.Stat(filepath.Join(e.dir, "blobs", up.BlobID)); !os.IsNotExist(err) {
		t.Fatal("blob of deleted account remains")
	}
	var view struct{ Friends []publicUser }
	mustJSON(t, ben.call("GET", "/v1/friends", nil, http.StatusOK), &view)
	if len(view.Friends) != 0 {
		t.Fatal("deleted account still listed as friend")
	}
}

func TestConfigRequiresInvite(t *testing.T) {
	t.Setenv("SNAPCRACK_INVITE_CODE", "")
	t.Setenv("SNAPCRACK_OPEN_REGISTRATION", "")
	if _, err := configFromEnv(); err == nil {
		t.Fatal("expected error without invite code")
	}
	t.Setenv("SNAPCRACK_INVITE_CODE", "long-enough-code")
	if _, err := configFromEnv(); err != nil {
		t.Fatal(err)
	}
}

func TestPushRetriesOnceWhenRateLimited(t *testing.T) {
	var mu sync.Mutex
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		calls++
		n := calls
		mu.Unlock()
		if n == 1 {
			w.Header().Set("Retry-After", "0")
			w.WriteHeader(http.StatusTooManyRequests)
			w.Write([]byte(`{"code":42901,"http":429,"error":"limit reached: too many requests"}`))
			return
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()
	var logs bytes.Buffer
	p := NewPusher(true, true, slog.New(slog.NewTextHandler(&logs, nil)))
	p.Notify("user", srv.URL+"/upSecretTopic", "inbox")
	p.Wait()
	if calls != 2 {
		t.Fatalf("calls = %d, want 2 (one retry)", calls)
	}
	if strings.Contains(logs.String(), "push failed") {
		t.Fatalf("retry should have succeeded: %s", logs.String())
	}
}

func TestPushFailureLogsHostAndReasonButNotTopic(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusForbidden)
		w.Write([]byte(`{"code":40301,"http":403,"error":"forbidden"}`))
	}))
	defer srv.Close()
	var logs bytes.Buffer
	p := NewPusher(true, true, slog.New(slog.NewTextHandler(&logs, nil)))
	p.Notify("user", srv.URL+"/upSecretTopic", "inbox")
	p.Wait()
	out := logs.String()
	if !strings.Contains(out, "push failed") || !strings.Contains(out, "forbidden") || !strings.Contains(out, "127.0.0.1") {
		t.Fatalf("log should name host and reason: %s", out)
	}
	if strings.Contains(out, "upSecretTopic") {
		t.Fatalf("log must not contain the topic: %s", out)
	}
}

// The own ntfy is reached inside the Docker network: its public name may resolve to a local
// address on the server (e.g. 127.0.1.1 from /etc/hosts), which the guard rightly refuses.
func TestPushToOwnNtfyGoesThroughInternalAddress(t *testing.T) {
	var gotPath, gotQuery, gotHost, gotBody string
	ntfy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		gotPath, gotQuery, gotHost, gotBody = r.URL.Path, r.URL.RawQuery, r.Host, string(body)
		w.WriteHeader(http.StatusOK)
	}))
	defer ntfy.Close()

	internal, err := ParseInternalPushHosts("push.example.org=" + ntfy.URL)
	if err != nil {
		t.Fatal(err)
	}
	var logs bytes.Buffer
	// Private addresses NOT allowed: only the configured internal route may reach them.
	p := NewPusher(false, false, slog.New(slog.NewTextHandler(&logs, nil)))
	p.SetInternal(internal)
	p.Notify("user", "https://push.example.org/upAbC123?up=1", "inbox")
	p.Wait()
	if gotPath != "/upAbC123" || gotQuery != "up=1" || gotHost != "push.example.org" || gotBody != `{"t":"inbox"}` {
		t.Fatalf("got path=%q query=%q host=%q body=%q, logs: %s", gotPath, gotQuery, gotHost, gotBody, logs.String())
	}
	// Other hosts are still guarded.
	if err := p.send("https://other.example.org.localhost/up", "inbox"); err == nil {
		t.Fatal("non-internal local address should be refused")
	}
}

func TestParseInternalPushHosts(t *testing.T) {
	got, err := ParseInternalPushHosts(" Push.Example.org=http://ntfy:80 , a.b=https://x:8443/base ")
	if err != nil || len(got) != 2 || got["push.example.org"].Host != "ntfy:80" || got["a.b"].Path != "/base" {
		t.Fatalf("got %v, %v", got, err)
	}
	for _, bad := range []string{"push.example.org", "x=ftp://y", "x=http://"} {
		if _, err := ParseInternalPushHosts(bad); err == nil {
			t.Errorf("%q should be rejected", bad)
		}
	}
	if got, err := ParseInternalPushHosts(""); err != nil || len(got) != 0 {
		t.Fatal("empty spec should be fine")
	}
}
