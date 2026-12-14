package dispatcher_test

import (
	"context"
	"io"
	"log/slog"
	"math"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/sink"
	"github.com/i1ich/mate-ledger/go/internal/testdb"
)

func TestBackoffStaysWithinItsBounds(t *testing.T) {
	int64n := rand.New(rand.NewPCG(1, 2)).Int64N // fixed seed
	const base, limit = time.Second, time.Hour

	for attempt, ceiling := range map[int]time.Duration{
		1: 2 * time.Second, 2: 4 * time.Second, 7: 128 * time.Second, 11: 2048 * time.Second,
		12: limit, 63: limit, 1000: limit, math.MaxInt: limit,
	} {
		lowest, highest := limit, time.Duration(0)
		for range 2000 {
			d := dispatcher.Backoff(attempt, base, limit, int64n)
			if d < 0 || d > ceiling {
				t.Fatalf("attempt %d: %s is outside [0, %s]", attempt, d, ceiling)
			}
			lowest, highest = min(lowest, d), max(highest, d)
		}
		// Full jitter: the whole range is used, not just the neighbourhood of the ceiling.
		if lowest > ceiling/10 || highest < ceiling*9/10 {
			t.Errorf("attempt %d: values only span [%s, %s] of [0, %s]", attempt, lowest, highest, ceiling)
		}
	}
}

// merchantAt registers one event for an endpoint served by the demo sink.
func merchantAt(t *testing.T, mode sink.Mode) (*testdb.DB, *dispatcher.Store, *sink.Sink) {
	t.Helper()
	db, store := newStore(t)
	demo := sink.New(mode, slog.New(slog.NewTextHandler(io.Discard, nil)))
	server := httptest.NewServer(demo)
	t.Cleanup(server.Close)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, server.URL+"/webhooks")
	db.Event(t, merchant)
	return db, store, demo
}

func attempts(t *testing.T, db *testdb.DB) int {
	t.Helper()
	return db.Count(t, "SELECT coalesce(max(attempts), 0) FROM webhooks.delivery")
}

func dead(t *testing.T, db *testdb.DB) int {
	t.Helper()
	return db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE status = 'DEAD'")
}

func TestSinkDownThenUpIsDelivered(t *testing.T) {
	db, store, demo := merchantAt(t, sink.Mode{Down: true})
	cfg := fastConfig()
	cfg.MaxAttempts = 1000 // the outage must end first, however slow the machine is

	start(t, store, &http.Client{}, cfg)
	eventually(t, "failed attempts", func() bool { return attempts(t, db) >= 3 })
	demo.SetMode(sink.Mode{})

	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
}

func TestDeadAfterTheLastAttemptAndReplayDelivers(t *testing.T) {
	binary := build(t)
	db, store, demo := merchantAt(t, sink.Mode{FailRate: 1, FailStatus: http.StatusServiceUnavailable})
	cfg := fastConfig()
	cfg.RetryBase, cfg.RetryCap = time.Millisecond, 10*time.Millisecond

	start(t, store, &http.Client{}, cfg)
	eventually(t, "a dead letter", func() bool { return dead(t, db) == 1 })
	time.Sleep(200 * time.Millisecond) // it must stay dead
	if got := len(demo.Received()); got != 8 || attempts(t, db) != 8 {
		t.Fatalf("%d requests, %d attempts, want 8", got, attempts(t, db))
	}
	if db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE last_error LIKE '%503%'") != 1 {
		t.Fatal("the reason of the last failure is lost")
	}

	demo.SetMode(sink.Mode{})
	var id uuid.UUID
	if err := db.Admin.QueryRow(context.Background(), "SELECT id FROM webhooks.delivery").Scan(&id); err != nil {
		t.Fatal(err)
	}
	replay := exec.Command(binary, "replay", id.String())
	replay.Env = append(replay.Environ(), "DATABASE_URL="+db.DispatcherURL)
	if out, err := replay.CombinedOutput(); err != nil {
		t.Fatalf("replay: %v\n%s", err, out)
	}

	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
	if attempts(t, db) != 1 {
		t.Fatalf("attempts %d, replay must start the count again", attempts(t, db))
	}
}

func TestOnlyDeadDeliveriesCanBeReplayed(t *testing.T) {
	db, store, _ := merchantAt(t, sink.Mode{})
	start(t, store, &http.Client{}, fastConfig())
	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
	var id uuid.UUID
	if err := db.Admin.QueryRow(context.Background(), "SELECT id FROM webhooks.delivery").Scan(&id); err != nil {
		t.Fatal(err)
	}

	for _, target := range []uuid.UUID{id, uuid.New()} {
		if replayed, err := store.Replay(context.Background(), target); err != nil || replayed {
			t.Errorf("%s: replayed %v, err %v", target, replayed, err)
		}
	}
}

// A dispatcher that dies during the last attempt leaves a row nobody may try again.
func TestLeaseThatExpiresOnTheLastAttemptBecomesDead(t *testing.T) {
	db, store, demo := merchantAt(t, sink.Mode{})
	ctx := context.Background()
	fanOut(t, store)
	db.Exec(t, `UPDATE webhooks.delivery
		SET status = 'IN_FLIGHT', attempts = 8, lease_until = now() - interval '1 second'`)

	if jobs, err := store.Claim(ctx, 10, time.Minute, 8); err != nil || len(jobs) != 0 {
		t.Fatalf("claimed a ninth attempt: %+v %v", jobs, err)
	}
	start(t, store, &http.Client{}, fastConfig())

	eventually(t, "a dead letter", func() bool { return dead(t, db) == 1 })
	if len(demo.Received()) != 0 || attempts(t, db) != 8 {
		t.Fatalf("sent %d times, attempts %d", len(demo.Received()), attempts(t, db))
	}
}
