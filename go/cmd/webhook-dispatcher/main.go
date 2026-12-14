// Command webhook-dispatcher copies core's outbox events into deliveries and sends them to the
// merchants' endpoints. Several instances may run against one database.
//
// "webhook-dispatcher replay <delivery id>" makes a DEAD delivery due again and exits.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
)

func main() {
	var cfg dispatcher.Config
	flag.IntVar(&cfg.Workers, "workers", 8, "deliveries sent at once")
	flag.DurationVar(&cfg.Lease, "lease", 30*time.Second, "how long a claimed delivery is reserved")
	flag.DurationVar(&cfg.SendTimeout, "send-timeout", 10*time.Second, "limit of one attempt; shorter than the lease")
	flag.DurationVar(&cfg.PollInterval, "poll", 500*time.Millisecond, "how often to look for new events and due deliveries")
	flag.DurationVar(&cfg.RetryBase, "retry-base", time.Second, "backoff: wait at most base*2^attempt")
	flag.DurationVar(&cfg.RetryCap, "retry-cap", time.Hour, "backoff: and never longer than this")
	flag.IntVar(&cfg.MaxAttempts, "max-attempts", 8, "attempts before a delivery is DEAD")
	flag.DurationVar(&cfg.Window, "window", 7*24*time.Hour, "how far back to look for uncopied events")
	allowPrivate := flag.Bool("allow-private", false,
		"let endpoints resolve to private and loopback addresses (local development only)")
	metricsAddr := flag.String("metrics-addr", "", "serve Prometheus metrics at http://<addr>/metrics (off if empty)")
	flag.Parse()

	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	var err error
	switch {
	case flag.NArg() == 0:
		err = run(cfg, *allowPrivate, *metricsAddr, log)
	case flag.Arg(0) == "replay" && flag.NArg() == 2:
		err = replay(flag.Arg(1), log)
	default:
		err = errors.New("usage: webhook-dispatcher [flags] [replay <delivery id>]")
	}
	if err != nil {
		log.Error("webhook-dispatcher stopped", "error", err)
		os.Exit(1)
	}
}

func connect(ctx context.Context) (*pgxpool.Pool, error) {
	url := os.Getenv("DATABASE_URL")
	if url == "" {
		return nil, errors.New("DATABASE_URL is not set")
	}
	return pgxpool.New(ctx, url)
}

func replay(delivery string, log *slog.Logger) error {
	id, err := uuid.Parse(delivery)
	if err != nil {
		return fmt.Errorf("delivery id %q: %w", delivery, err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	pool, err := connect(ctx)
	if err != nil {
		return err
	}
	defer pool.Close()

	replayed, err := dispatcher.NewStore(pool).Replay(ctx, id)
	if err != nil {
		return err
	}
	if !replayed {
		return fmt.Errorf("no dead delivery %s", id)
	}
	log.Info("delivery will be sent again", "delivery", id)
	return nil
}

func run(cfg dispatcher.Config, allowPrivate bool, metricsAddr string, log *slog.Logger) error {
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	pool, err := connect(ctx)
	if err != nil {
		return err
	}
	defer pool.Close()

	d, err := dispatcher.New(dispatcher.NewStore(pool), dispatcher.NewClient(allowPrivate), cfg, log)
	if err != nil {
		return err
	}
	if metricsAddr != "" {
		listener, err := net.Listen("tcp", metricsAddr)
		if err != nil {
			return fmt.Errorf("metrics: %w", err)
		}
		mux := http.NewServeMux()
		mux.Handle("GET /metrics", d.Metrics())
		server := &http.Server{Handler: mux, ReadHeaderTimeout: 5 * time.Second}
		defer server.Close()
		go func() {
			if err := server.Serve(listener); !errors.Is(err, http.ErrServerClosed) {
				log.Error("metrics server stopped", "error", err)
			}
		}()
	}
	log.Info("webhook-dispatcher started", "workers", cfg.Workers, "allow_private", allowPrivate)
	d.Run(ctx)
	return nil
}
