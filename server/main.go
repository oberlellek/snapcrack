// Command snapcrack-server is the small mailbox server behind the Snapcrack app.
//
// It only ever sees end-to-end encrypted envelopes and files. A message is deleted as soon as
// the recipient confirms it, and after the retention period at the latest.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"syscall"
	"time"
)

func main() {
	log := slog.New(slog.NewTextHandler(os.Stdout, nil))
	cfg, err := configFromEnv()
	if err != nil {
		log.Error("configuration", "err", err)
		os.Exit(2)
	}
	if err := run(cfg, log); err != nil {
		log.Error("server stopped", "err", err)
		os.Exit(1)
	}
}

func configFromEnv() (Config, error) {
	cfg := Config{
		Listen:           envOr("SNAPCRACK_LISTEN", ":8080"),
		DataDir:          envOr("SNAPCRACK_DATA_DIR", "/data"),
		InviteCode:       os.Getenv("SNAPCRACK_INVITE_CODE"),
		OpenRegistration: os.Getenv("SNAPCRACK_OPEN_REGISTRATION") == "1",
		PushAllowPrivate: os.Getenv("SNAPCRACK_PUSH_ALLOW_PRIVATE") == "1",
		PushAllowHTTP:    os.Getenv("SNAPCRACK_PUSH_ALLOW_HTTP") == "1",
	}
	hours, err := strconv.Atoi(envOr("SNAPCRACK_RETENTION_HOURS", "168"))
	if err != nil || hours < 1 {
		return cfg, errors.New("SNAPCRACK_RETENTION_HOURS must be a positive number")
	}
	cfg.Retention = time.Duration(hours) * time.Hour
	mb, err := strconv.Atoi(envOr("SNAPCRACK_MAX_BLOB_MB", "200"))
	if err != nil || mb < 1 {
		return cfg, errors.New("SNAPCRACK_MAX_BLOB_MB must be a positive number")
	}
	cfg.MaxBlobBytes = int64(mb) * 1024 * 1024
	internal, err := ParseInternalPushHosts(os.Getenv("SNAPCRACK_PUSH_INTERNAL"))
	if err != nil {
		return cfg, err
	}
	cfg.PushInternal = internal
	if cfg.InviteCode == "" && !cfg.OpenRegistration {
		return cfg, errors.New("set SNAPCRACK_INVITE_CODE (or SNAPCRACK_OPEN_REGISTRATION=1 to let anyone register)")
	}
	if cfg.InviteCode != "" && len(cfg.InviteCode) < 8 {
		return cfg, errors.New("SNAPCRACK_INVITE_CODE should be at least 8 characters")
	}
	return cfg, nil
}

func envOr(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

func run(cfg Config, log *slog.Logger) error {
	store, err := OpenStore(cfg.DataDir)
	if err != nil {
		return fmt.Errorf("open store: %w", err)
	}
	defer store.Close()

	srv := NewServer(cfg, store, log)
	httpServer := &http.Server{
		Addr:              cfg.Listen,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
		// No read/write timeout: uploads, downloads and the event stream may take a while.
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	go srv.janitor(ctx)

	errCh := make(chan error, 1)
	go func() {
		log.Info("listening", "addr", cfg.Listen, "retention", cfg.Retention.String(), "inviteRequired", !cfg.OpenRegistration)
		errCh <- httpServer.ListenAndServe()
	}()

	select {
	case err := <-errCh:
		return err
	case <-ctx.Done():
	}
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	err = httpServer.Shutdown(shutdownCtx)
	srv.pusher.Wait()
	return err
}

// janitor enforces the retention period every few minutes.
func (s *Server) janitor(ctx context.Context) {
	tick := time.NewTicker(10 * time.Minute)
	defer tick.Stop()
	for {
		expired, err := s.store.Cleanup(ctx, s.cfg.Retention)
		if err != nil && ctx.Err() == nil {
			s.log.Warn("cleanup failed", "err", err)
		} else if expired > 0 {
			s.log.Info("expired undelivered messages", "count", expired)
		}
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		}
	}
}
