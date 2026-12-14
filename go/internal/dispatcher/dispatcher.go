package dispatcher

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/signature"
)

const (
	recordTimeout = 5 * time.Second
	maxResponse   = 64 << 10
	maxError      = 500
)

// Config tunes a dispatcher.
type Config struct {
	// Workers is how many deliveries are sent at once.
	Workers int
	// Lease is how long a claimed delivery belongs to this dispatcher. A delivery left behind by
	// a dead one waits this long before somebody else picks it up.
	Lease time.Duration
	// SendTimeout bounds one attempt. It must be shorter than Lease.
	SendTimeout time.Duration
	// PollInterval is how often the outbox is copied and an idle dispatcher looks for work.
	PollInterval time.Duration
	// RetryDelay is how long a failed delivery waits for its next attempt.
	RetryDelay time.Duration
	// Window is how far back the fan-out looks for uncopied events.
	Window time.Duration
}

func (c Config) validate() error {
	switch {
	case c.Workers < 1:
		return errors.New("workers must be at least 1")
	case c.SendTimeout <= 0 || c.PollInterval <= 0 || c.RetryDelay < 0 || c.Window <= 0:
		return errors.New("send timeout, poll interval and window must be positive")
	case c.SendTimeout >= c.Lease:
		return fmt.Errorf("send timeout %s must be shorter than the lease %s", c.SendTimeout, c.Lease)
	}
	return nil
}

// Dispatcher delivers events at least once: a merchant can receive one twice (for example when
// the dispatcher dies after sending and before recording it) and must deduplicate by event id.
type Dispatcher struct {
	store  *Store
	client *http.Client
	cfg    Config
	log    *slog.Logger
}

// New checks the configuration and returns a dispatcher that sends with the given client.
func New(store *Store, client *http.Client, cfg Config, log *slog.Logger) (*Dispatcher, error) {
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	return &Dispatcher{store: store, client: client, cfg: cfg, log: log}, nil
}

// Run copies and delivers until ctx is cancelled. It then claims nothing more, lets the sends in
// progress finish and records their results before returning.
func (d *Dispatcher) Run(ctx context.Context) {
	var wg sync.WaitGroup
	wg.Go(func() { d.copyEvents(ctx) })
	d.deliver(ctx, &wg)
	wg.Wait()
}

func (d *Dispatcher) copyEvents(ctx context.Context) {
	for ctx.Err() == nil {
		if _, err := d.store.FanOut(ctx, d.cfg.Window); err != nil && ctx.Err() == nil {
			d.log.Error("cannot copy events", "error", err)
		}
		sleep(ctx, d.cfg.PollInterval)
	}
}

// deliver claims only as many rows as there are idle workers, so that every claimed delivery is
// sent at once and none sits in a queue while its lease runs out.
func (d *Dispatcher) deliver(ctx context.Context, wg *sync.WaitGroup) {
	idle := make(chan struct{}, d.cfg.Workers)
	for range d.cfg.Workers {
		idle <- struct{}{}
	}
	for {
		free := 0
		select {
		case <-ctx.Done():
			return
		case <-idle:
			free = 1
		}
		for more := true; more && free < d.cfg.Workers; {
			select {
			case <-idle:
				free++
			default:
				more = false
			}
		}

		// Taken before the claim, so it is never later than the start of the lease.
		claimed := time.Now()
		jobs, err := d.store.Claim(ctx, free, d.cfg.Lease)
		if err != nil && ctx.Err() == nil {
			d.log.Error("cannot claim deliveries", "error", err)
		}
		for _, j := range jobs {
			wg.Go(func() {
				defer func() { idle <- struct{}{} }()
				// Shutting down does not cut a send short; its deadline does.
				d.attempt(context.WithoutCancel(ctx), j, claimed.Add(d.cfg.SendTimeout))
			})
		}
		for range free - len(jobs) {
			idle <- struct{}{}
		}
		if len(jobs) == 0 {
			sleep(ctx, d.cfg.PollInterval)
		}
	}
}

// attempt sends one delivery and writes the outcome in a short transaction of its own.
func (d *Dispatcher) attempt(ctx context.Context, j Job, deadline time.Time) {
	sendCtx, cancel := context.WithDeadline(ctx, deadline)
	sendErr := d.send(sendCtx, j)
	cancel()

	ctx, cancel = context.WithTimeout(ctx, recordTimeout)
	defer cancel()
	log := d.log.With("delivery", j.ID, "event", j.EventID, "type", j.EventType, "attempt", j.Attempt)

	var owned bool
	var err error
	if sendErr == nil {
		owned, err = d.store.MarkDelivered(ctx, j)
		log.Info("delivered")
	} else {
		reason := sendErr.Error()
		if len(reason) > maxError {
			reason = reason[:maxError]
		}
		owned, err = d.store.MarkFailed(ctx, j, strings.ToValidUTF8(reason, ""), d.cfg.RetryDelay)
		log.Warn("attempt failed", "error", sendErr)
	}
	switch {
	case err != nil:
		// The row stays IN_FLIGHT and is sent again once the lease is over.
		log.Error("cannot record the result", "error", err)
	case !owned:
		log.Warn("lease was lost, result ignored")
	}
}

type envelope struct {
	ID        string          `json:"id"`
	Type      string          `json:"type"`
	CreatedAt time.Time       `json:"created_at"`
	Data      json.RawMessage `json:"data"`
}

func (d *Dispatcher) send(ctx context.Context, j Job) error {
	body, err := json.Marshal(envelope{j.EventID.String(), j.EventType, j.CreatedAt.UTC(), j.Payload})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, j.URL, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", "mate-ledger-webhooks")
	req.Header.Set("Mate-Event-Id", j.EventID.String())
	// Signed now, not at claim time, so every retry carries a fresh timestamp.
	req.Header.Set(signature.HeaderName, signature.Header(time.Now(), body, j.Secrets...))

	resp, err := d.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	// Reading the (bounded) rest lets the connection be reused.
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, maxResponse))
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		return fmt.Errorf("endpoint answered %d", resp.StatusCode)
	}
	return nil
}

func sleep(ctx context.Context, d time.Duration) {
	select {
	case <-ctx.Done():
	case <-time.After(d):
	}
}
