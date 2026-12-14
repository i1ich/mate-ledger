// Command webhook-dispatcher copies core's outbox events into deliveries and sends them to the
// merchants' endpoints. Several instances may run against one database.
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

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
)

func main() {
	var cfg dispatcher.Config
	flag.IntVar(&cfg.Workers, "workers", 8, "deliveries sent at once")
	flag.DurationVar(&cfg.Lease, "lease", 30*time.Second, "how long a claimed delivery is reserved")
	flag.DurationVar(&cfg.SendTimeout, "send-timeout", 10*time.Second, "limit of one attempt; shorter than the lease")
	flag.DurationVar(&cfg.PollInterval, "poll", 500*time.Millisecond, "how often to look for new events and due deliveries")
	flag.DurationVar(&cfg.RetryDelay, "retry-delay", 5*time.Second, "wait before a failed delivery is tried again")
	flag.DurationVar(&cfg.Window, "window", 7*24*time.Hour, "how far back to look for uncopied events")
	flag.Parse()

	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	if err := run(cfg, log); err != nil {
		log.Error("webhook-dispatcher stopped", "error", err)
		os.Exit(1)
	}
}

func run(cfg dispatcher.Config, log *slog.Logger) error {
	url := os.Getenv("DATABASE_URL")
	if url == "" {
		return errors.New("DATABASE_URL is not set")
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	pool, err := pgxpool.New(ctx, url)
	if err != nil {
		return err
	}
	defer pool.Close()

	d, err := dispatcher.New(dispatcher.NewStore(pool), &http.Client{}, cfg, log)
	if err != nil {
		return err
	}
	log.Info("webhook-dispatcher started", "workers", cfg.Workers)
	d.Run(ctx)
	return nil
}
