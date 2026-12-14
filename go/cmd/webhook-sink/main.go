// Command webhook-sink is the demo merchant endpoint. Flags set the initial failure mode;
// PUT /admin/mode changes it at runtime.
package main

import (
	"context"
	"errors"
	"flag"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/sink"
)

func main() {
	var mode sink.Mode
	addr := flag.String("addr", ":8090", "listen address")
	flag.BoolVar(&mode.Down, "down", false, "drop every connection without a response")
	flag.Float64Var(&mode.FailRate, "fail-rate", 0, "share of requests (0..1) that fail")
	flag.IntVar(&mode.FailStatus, "status", http.StatusInternalServerError, "status code of a failed request")
	flag.DurationVar(&mode.Slow, "slow", 0, "delay before every answer, e.g. 5s")
	flag.Parse()

	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := mode.Validate(); err != nil {
		log.Error("invalid flags", "error", err)
		os.Exit(2)
	}
	if err := run(*addr, mode, log); err != nil {
		log.Error("webhook-sink stopped", "error", err)
		os.Exit(1)
	}
}

func run(addr string, mode sink.Mode, log *slog.Logger) error {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	srv := &http.Server{Addr: addr, Handler: sink.New(mode, log), ReadHeaderTimeout: 5 * time.Second}
	failed := make(chan error, 1)
	go func() { failed <- srv.ListenAndServe() }()
	log.Info("webhook-sink listening", "addr", addr)

	select {
	case err := <-failed:
		return err
	case <-ctx.Done():
		shutdown, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := srv.Shutdown(shutdown); err != nil && !errors.Is(err, context.DeadlineExceeded) {
			return err
		}
		return nil
	}
}
