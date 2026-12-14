package dispatcher_test

import (
	"context"
	"sync"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/testdb"
)

const window = 7 * 24 * time.Hour

func fanOut(t *testing.T, store *dispatcher.Store) int64 {
	t.Helper()
	n, err := store.FanOut(context.Background(), window)
	if err != nil {
		t.Fatal(err)
	}
	return n
}

func deliveriesOf(t *testing.T, db *testdb.DB, event uuid.UUID) int {
	t.Helper()
	return db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE event_id = $1", event)
}

// A transaction that started first can commit last. "Everything newer than the last one copied"
// would skip its event for ever.
func TestEventCommittedLateIsStillCopied(t *testing.T) {
	db, store := newStore(t)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, "http://sink.test/webhooks")
	ctx := context.Background()

	slow, err := db.Admin.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = slow.Rollback(ctx) }()
	late := uuid.New()
	if _, err := slow.Exec(ctx, testdb.InsertEvent, late, merchant); err != nil {
		t.Fatal(err)
	}
	early := db.Event(t, merchant)

	if n := fanOut(t, store); n != 1 || deliveriesOf(t, db, early) != 1 {
		t.Fatalf("first run copied %d", n)
	}
	if err := slow.Commit(ctx); err != nil {
		t.Fatal(err)
	}
	if db.Count(t, `SELECT count(*) FROM core.outbox_event a, core.outbox_event b
		WHERE a.id = $1 AND b.id = $2 AND a.created_at < b.created_at`, late, early) != 1 {
		t.Fatal("test setup: the late event should carry the older timestamp")
	}
	if n := fanOut(t, store); n != 1 || deliveriesOf(t, db, late) != 1 {
		t.Fatalf("second run copied %d", n)
	}
}

func TestRunningFanOutTwiceCreatesNoDuplicates(t *testing.T) {
	db, store := newStore(t)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, "http://sink.test/a")
	db.Endpoint(t, merchant, "http://sink.test/b")
	event := db.Event(t, merchant)

	if n := fanOut(t, store); n != 2 {
		t.Fatalf("copied %d, want one per endpoint", n)
	}
	if n := fanOut(t, store); n != 0 || deliveriesOf(t, db, event) != 2 {
		t.Fatalf("second run copied %d", n)
	}
}

func TestParallelFanOutsCreateNoDuplicates(t *testing.T) {
	db, store := newStore(t)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, "http://sink.test/webhooks")
	for range 50 {
		db.Event(t, merchant)
	}

	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if _, err := store.FanOut(context.Background(), window); err != nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()

	if n := db.Count(t, "SELECT count(*) FROM webhooks.delivery"); n != 50 {
		t.Fatalf("%d deliveries for 50 events", n)
	}
}

func TestEventGoesOnlyToEndpointsOfItsMerchant(t *testing.T) {
	db, store := newStore(t)
	merchant, other := db.Merchant(t), db.Merchant(t)
	db.Endpoint(t, other, "http://sink.test/other")
	db.Event(t, merchant)

	if n := fanOut(t, store); n != 0 {
		t.Fatalf("copied %d", n)
	}
}

func TestEventsOlderThanTheWindowOrTheEndpointAreNotCopied(t *testing.T) {
	db, store := newStore(t)
	merchant := db.Merchant(t)
	endpoint := db.Endpoint(t, merchant, "http://sink.test/webhooks")
	db.Exec(t, "UPDATE core.webhook_endpoint SET created_at = now() - interval '30 days' WHERE id = $1", endpoint)
	old := db.Event(t, merchant)
	db.Exec(t, "UPDATE core.outbox_event SET created_at = now() - interval '8 days' WHERE id = $1", old)

	before := db.Event(t, merchant)
	db.Exec(t, "UPDATE core.outbox_event SET created_at = now() - interval '2 hours' WHERE id = $1", before)
	newcomer := db.Endpoint(t, merchant, "http://sink.test/new") // registered one hour ago

	fanOut(t, store)

	if deliveriesOf(t, db, old) != 0 {
		t.Fatal("copied an event older than the window")
	}
	if db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE endpoint_id = $1", newcomer) != 0 {
		t.Fatal("a new endpoint received history from before it existed")
	}
	if deliveriesOf(t, db, before) != 1 {
		t.Fatal("the older endpoint should still get the event")
	}
}

func TestDispatcherRoleCannotTouchTheLedgerOrWriteCoreTables(t *testing.T) {
	db := server.New(t)
	ctx := context.Background()
	pool, err := pgxpool.New(ctx, db.DispatcherURL)
	if err != nil {
		t.Fatal(err)
	}
	defer pool.Close()

	for _, sql := range []string{
		"SELECT count(*) FROM core.posting",
		"SELECT count(*) FROM core.merchant",
		"DELETE FROM core.outbox_event",
		"UPDATE core.webhook_endpoint SET url = 'x'",
	} {
		if _, err := pool.Exec(ctx, sql); err == nil {
			t.Errorf("the dispatcher role may run: %s", sql)
		}
	}
}
