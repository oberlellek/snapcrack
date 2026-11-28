package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// Hub fans out "something changed" events to connected apps (server-sent events).
// Events carry no content, only a kind: "inbox" or "friends".
type Hub struct {
	mu   sync.Mutex
	subs map[string]map[chan string]struct{}
}

func NewHub() *Hub { return &Hub{subs: map[string]map[chan string]struct{}{}} }

func (h *Hub) Subscribe(userID string) chan string {
	ch := make(chan string, 8)
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.subs[userID] == nil {
		h.subs[userID] = map[chan string]struct{}{}
	}
	h.subs[userID][ch] = struct{}{}
	return ch
}

func (h *Hub) Unsubscribe(userID string, ch chan string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	delete(h.subs[userID], ch)
	if len(h.subs[userID]) == 0 {
		delete(h.subs, userID)
	}
}

func (h *Hub) Notify(userID, kind string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for ch := range h.subs[userID] {
		select {
		case ch <- kind:
		default: // slow client, it will sync anyway
		}
	}
}

// Pusher wakes up phones through their UnifiedPush endpoint (e.g. ntfy). The push body is a
// content-free wake-up call; the app then fetches and decrypts its inbox itself.
type Pusher struct {
	client    *http.Client
	allowHTTP bool
	// Push hosts that are delivered inside the Docker network instead (own ntfy), e.g.
	// "push.example.org" -> http://ntfy:80. Configured by the admin, so not subject to the
	// private-address guard.
	internal       map[string]*url.URL
	internalClient *http.Client
	log            *slog.Logger
	sem            chan struct{}
	onGone         func(userID, endpoint string)
	wg             sync.WaitGroup
}

func NewPusher(allowPrivate, allowHTTP bool, log *slog.Logger) *Pusher {
	dialer := &net.Dialer{
		Timeout: 5 * time.Second,
		// Endpoints come from users, so never let them point at our own network.
		Control: func(network, address string, _ syscall.RawConn) error {
			if allowPrivate {
				return nil
			}
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return err
			}
			ip := net.ParseIP(host)
			if ip == nil || isPrivateIP(ip) {
				return fmt.Errorf("push endpoint address %s is not allowed", host)
			}
			return nil
		},
	}
	transport := &http.Transport{
		Proxy:                 nil,
		DialContext:           dialer.DialContext,
		TLSHandshakeTimeout:   5 * time.Second,
		ResponseHeaderTimeout: 10 * time.Second,
		MaxIdleConnsPerHost:   4,
		IdleConnTimeout:       90 * time.Second,
	}
	return &Pusher{
		client: &http.Client{
			Transport: transport,
			Timeout:   15 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		allowHTTP: allowHTTP,
		log:       log,
		sem:       make(chan struct{}, 16),
		internal:  map[string]*url.URL{},
		internalClient: &http.Client{
			Timeout: 15 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

// ParseInternalPushHosts reads "host=http://base[,host2=http://base2]".
func ParseInternalPushHosts(spec string) (map[string]*url.URL, error) {
	out := map[string]*url.URL{}
	for _, entry := range strings.Split(spec, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		host, base, ok := strings.Cut(entry, "=")
		u, err := url.Parse(strings.TrimSpace(base))
		if !ok || err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
			return nil, fmt.Errorf("invalid internal push host %q (want host=http://address)", entry)
		}
		out[strings.ToLower(strings.TrimSpace(host))] = u
	}
	return out, nil
}

// SetInternal routes pushes for the given public hosts to internal addresses.
func (p *Pusher) SetInternal(hosts map[string]*url.URL) { p.internal = hosts }

var cgnat = &net.IPNet{IP: net.IPv4(100, 64, 0, 0), Mask: net.CIDRMask(10, 32)}

func isPrivateIP(ip net.IP) bool {
	return ip.IsLoopback() || ip.IsPrivate() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsInterfaceLocalMulticast() || ip.IsMulticast() || cgnat.Contains(ip)
}

// ValidateEndpoint checks the endpoint an app wants to be woken up through.
func (p *Pusher) ValidateEndpoint(endpoint string) error {
	if endpoint == "" {
		return nil
	}
	if len(endpoint) > 2048 {
		return errors.New("endpoint too long")
	}
	u, err := url.Parse(endpoint)
	if err != nil || u.Host == "" {
		return errors.New("endpoint is not a valid URL")
	}
	if u.Scheme != "https" && !(p.allowHTTP && u.Scheme == "http") {
		return errors.New("endpoint must use https")
	}
	if u.User != nil {
		return errors.New("endpoint must not contain credentials")
	}
	return nil
}

// Notify sends the wake-up call in the background.
func (p *Pusher) Notify(userID, endpoint, kind string) {
	if endpoint == "" || p.ValidateEndpoint(endpoint) != nil {
		return
	}
	p.wg.Add(1)
	go func() {
		defer p.wg.Done()
		p.sem <- struct{}{}
		defer func() { <-p.sem }()
		host := endpointHost(endpoint)
		err := p.send(endpoint, kind)
		// Rate limited (e.g. ntfy answering 429): wait as asked (max 30 s) and try once more.
		var pe *pushError
		if errors.As(err, &pe) && pe.status == http.StatusTooManyRequests {
			time.Sleep(min(pe.retryAfter, 30*time.Second))
			err = p.send(endpoint, kind)
		}
		switch {
		case err == nil:
		case errors.Is(err, errEndpointGone):
			p.log.Info("push endpoint gone, removing it", "host", host)
			if p.onGone != nil {
				p.onGone(userID, endpoint)
			}
		default:
			// Only the host is logged: the rest of the endpoint URL is the device's secret topic.
			p.log.Warn("push failed", "host", host, "err", err)
		}
	}()
}

var errEndpointGone = errors.New("endpoint gone")

// pushError is a non-success answer from the push server, with its explanation.
type pushError struct {
	status     int
	retryAfter time.Duration
	detail     string
}

func (e *pushError) Error() string {
	if e.detail == "" {
		return fmt.Sprintf("push endpoint answered %d", e.status)
	}
	return fmt.Sprintf("push endpoint answered %d: %s", e.status, e.detail)
}

func endpointHost(endpoint string) string {
	if u, err := url.Parse(endpoint); err == nil {
		return u.Host
	}
	return "?"
}

const defaultRetryDelay = 5 * time.Second

func (p *Pusher) send(endpoint, kind string) error {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	target, client, host := endpoint, p.client, ""
	if u, err := url.Parse(endpoint); err == nil {
		if base, ok := p.internal[strings.ToLower(u.Hostname())]; ok {
			internal := *base
			internal.Path = strings.TrimSuffix(base.Path, "/") + u.Path
			internal.RawQuery = u.RawQuery
			target, client, host = internal.String(), p.internalClient, u.Host
		}
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target, strings.NewReader(`{"t":"`+kind+`"}`))
	if err != nil {
		return err
	}
	if host != "" {
		req.Host = host
	}
	req.Header.Set("Content-Type", "application/json")
	// Web Push style headers; ntfy ignores them, other distributors may need them.
	req.Header.Set("TTL", "86400")
	req.Header.Set("Urgency", "high")
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	switch {
	case resp.StatusCode == http.StatusNotFound || resp.StatusCode == http.StatusGone:
		return errEndpointGone
	case resp.StatusCode >= 300:
		// ntfy explains errors in a short JSON body, e.g. which limit was hit.
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 300))
		detail := strings.Join(strings.Fields(string(body)), " ")
		retry := defaultRetryDelay
		if secs, err := strconv.Atoi(resp.Header.Get("Retry-After")); err == nil && secs >= 0 {
			retry = time.Duration(secs) * time.Second
		}
		return &pushError{status: resp.StatusCode, retryAfter: retry, detail: detail}
	}
	return nil
}

// Wait blocks until all in-flight pushes are done (used on shutdown and in tests).
func (p *Pusher) Wait() { p.wg.Wait() }
