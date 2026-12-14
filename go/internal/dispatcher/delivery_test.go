package dispatcher_test

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os/exec"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/testdb"
)

func fastConfig() dispatcher.Config {
	return dispatcher.Config{
		Workers:      4,
		Lease:        5 * time.Second,
		SendTimeout:  2 * time.Second,
		PollInterval: 20 * time.Millisecond,
		RetryBase:    25 * time.Millisecond,
		RetryCap:     50 * time.Millisecond,
		MaxAttempts:  8,
		Window:       window,
	}
}

// start runs a dispatcher until the returned function is called, which also waits for it to end.
func start(t *testing.T, store *dispatcher.Store, client *http.Client, cfg dispatcher.Config) (stop func()) {
	t.Helper()
	d, err := dispatcher.New(store, client, cfg, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err != nil {
		t.Fatal(err)
	}
	return run(t, d)
}

// run starts a dispatcher that the test has built itself; see start.
func run(t *testing.T, d *dispatcher.Dispatcher) (stop func()) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		d.Run(ctx)
	}()
	stop = func() {
		cancel()
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Error("dispatcher did not stop")
		}
	}
	t.Cleanup(stop)
	return stop
}

func eventually(t *testing.T, what string, condition func() bool) {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	for !condition() {
		if time.Now().After(deadline) {
			t.Fatal("timed out waiting for " + what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

func delivered(t *testing.T, db *testdb.DB) int {
	t.Helper()
	return db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE status = 'DELIVERED'")
}

type countingTransport struct{ sent atomic.Int64 }

func (c *countingTransport) RoundTrip(r *http.Request) (*http.Response, error) {
	c.sent.Add(1)
	return http.DefaultTransport.RoundTrip(r)
}

func TestSendsTheEventAndMarksItDelivered(t *testing.T) {
	db, store := newStore(t)
	type request struct {
		header http.Header
		body   []byte
	}
	got := make(chan request, 10)
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		got <- request{r.Header, body}
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	event := db.Event(t, merchant)

	start(t, store, &http.Client{}, fastConfig())
	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })

	r := <-got
	var body struct {
		ID        string          `json:"id"`
		Type      string          `json:"type"`
		CreatedAt time.Time       `json:"created_at"`
		Data      json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(r.body, &body); err != nil {
		t.Fatal(err)
	}
	if body.ID != event.String() || body.Type != "payment.captured" || body.CreatedAt.IsZero() ||
		string(body.Data) == "" {
		t.Fatalf("body %s", r.body)
	}
	if r.header.Get("Content-Type") != "application/json" || r.header.Get("Mate-Event-Id") != event.String() {
		t.Fatalf("headers %v", r.header)
	}
	if len(got) != 0 {
		t.Fatal("sent more than once")
	}
}

func TestTwoInstancesNeverSendTheSameDeliveryAtTheSameTime(t *testing.T) {
	db, _ := newStore(t)
	var mu sync.Mutex
	active, total := map[string]bool{}, map[string]int{}
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		id := r.Header.Get("Mate-Event-Id")
		mu.Lock()
		if active[id] {
			t.Errorf("event %s is being sent twice at once", id)
		}
		active[id] = true
		total[id]++
		mu.Unlock()
		time.Sleep(5 * time.Millisecond)
		mu.Lock()
		active[id] = false
		mu.Unlock()
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	const events = 200
	for range events {
		db.Event(t, merchant)
	}

	var transports [2]countingTransport
	for i := range transports {
		pool, err := pgxpool.New(context.Background(), db.DispatcherURL)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(pool.Close)
		start(t, dispatcher.NewStore(pool), &http.Client{Transport: &transports[i]}, fastConfig())
	}
	eventually(t, "all deliveries", func() bool { return delivered(t, db) == events })

	mu.Lock()
	defer mu.Unlock()
	for id, n := range total {
		if n != 1 {
			t.Errorf("event %s sent %d times", id, n)
		}
	}
	if len(total) != events {
		t.Errorf("%d events arrived", len(total))
	}
	for i := range transports {
		if transports[i].sent.Load() == 0 {
			t.Errorf("instance %d sent nothing, so the test proved nothing", i)
		}
	}
}

func TestParallelClaimsTakeDifferentRows(t *testing.T) {
	db, store := newStore(t)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, "http://sink.test/")
	for range 100 {
		db.Event(t, merchant)
	}
	fanOut(t, store)

	var mu sync.Mutex
	claimed := map[uuid.UUID]int{}
	var wg sync.WaitGroup
	for range 10 {
		wg.Go(func() {
			jobs, err := store.Claim(context.Background(), 10, time.Minute, 8)
			if err != nil {
				t.Error(err)
			}
			mu.Lock()
			defer mu.Unlock()
			for _, j := range jobs {
				claimed[j.ID]++
			}
		})
	}
	wg.Wait()

	for id, n := range claimed {
		if n != 1 {
			t.Errorf("delivery %s claimed %d times", id, n)
		}
	}
}

func TestExpiredLeaseIsClaimedAgainAndTheOldOwnerIsIgnored(t *testing.T) {
	db, store := newStore(t)
	ctx := context.Background()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, "http://sink.test/")
	db.Event(t, merchant)
	fanOut(t, store)
	claim := func(lease time.Duration) []dispatcher.Job {
		t.Helper()
		jobs, err := store.Claim(ctx, 10, lease, 8)
		if err != nil {
			t.Fatal(err)
		}
		return jobs
	}

	first := claim(300 * time.Millisecond) // and then the owner "dies"
	if len(first) != 1 || first[0].Attempt != 1 {
		t.Fatalf("first claim %+v", first)
	}
	if jobs := claim(time.Minute); len(jobs) != 0 {
		t.Fatal("claimed a row whose lease is still running")
	}
	time.Sleep(400 * time.Millisecond)
	second := claim(time.Minute)
	if len(second) != 1 || second[0].ID != first[0].ID || second[0].Attempt != 2 {
		t.Fatalf("second claim %+v", second)
	}

	owned, err := store.MarkFailed(ctx, first[0], "too late", time.Second)
	if err != nil || owned {
		t.Fatalf("the old owner changed the row: %v %v", owned, err)
	}
	owned, err = store.MarkDelivered(ctx, second[0])
	if err != nil || !owned || delivered(t, db) != 1 {
		t.Fatalf("the new owner could not finish: %v %v", owned, err)
	}
}

func TestFailedAttemptIsRecordedAndRetried(t *testing.T) {
	db, store := newStore(t)
	var calls atomic.Int64
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		if calls.Add(1) < 3 {
			w.WriteHeader(http.StatusServiceUnavailable)
		}
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	db.Event(t, merchant)

	start(t, store, &http.Client{}, fastConfig())
	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })

	if n := db.Count(t, "SELECT attempts FROM webhooks.delivery"); n != 3 {
		t.Fatalf("attempts %d", n)
	}
}

func TestSendThatExceedsItsTimeoutGoesBackToPending(t *testing.T) {
	db, store := newStore(t)
	release := make(chan struct{})
	sink := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { <-release }))
	defer sink.Close()
	defer close(release)
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	db.Event(t, merchant)
	cfg := fastConfig()
	cfg.SendTimeout = 100 * time.Millisecond
	cfg.RetryBase, cfg.RetryCap = time.Hour, time.Hour

	start(t, store, &http.Client{}, cfg)

	eventually(t, "a recorded timeout", func() bool {
		return db.Count(t, `SELECT count(*) FROM webhooks.delivery
			WHERE status = 'PENDING' AND attempts = 1 AND last_error LIKE '%deadline%'`) == 1
	})
}

func TestStoppingLetsTheSendInProgressFinish(t *testing.T) {
	db, store := newStore(t)
	arrived := make(chan struct{}, 1)
	sink := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		arrived <- struct{}{}
		time.Sleep(300 * time.Millisecond)
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	db.Event(t, merchant)
	stop := start(t, store, &http.Client{}, fastConfig())

	<-arrived
	stop()

	if delivered(t, db) != 1 {
		t.Fatal("the result of the send in progress was lost")
	}
}

// build compiles the dispatcher command for the tests that need it as a process.
func build(t *testing.T) string {
	t.Helper()
	binary := filepath.Join(t.TempDir(), "webhook-dispatcher")
	if out, err := exec.Command("go", "build", "-o", binary, "../../cmd/webhook-dispatcher").CombinedOutput(); err != nil {
		t.Fatalf("build: %v\n%s", err, out)
	}
	return binary
}

// The real thing: the process is killed while the merchant is handling its requests.
func TestKilledDispatcherLosesNoEvents(t *testing.T) {
	binary := build(t)
	db, _ := newStore(t)
	var hang atomic.Bool
	hang.Store(true)
	var hanging atomic.Int64
	var mu sync.Mutex
	acknowledged := map[string]bool{}
	sink := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		if hang.Load() {
			hanging.Add(1)
			_, _ = io.Copy(io.Discard, r.Body) // lets the server notice the dead connection
			<-r.Context().Done()
			return
		}
		mu.Lock()
		defer mu.Unlock()
		acknowledged[r.Header.Get("Mate-Event-Id")] = true
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	const events = 20
	for range events {
		db.Event(t, merchant)
	}
	run := func() *exec.Cmd {
		cmd := exec.Command(binary, "--workers=4", "--lease=2s", "--send-timeout=1500ms", "--poll=50ms", "--allow-private")
		cmd.Env = append(cmd.Environ(), "DATABASE_URL="+db.DispatcherURL)
		if err := cmd.Start(); err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() {
			_ = cmd.Process.Kill()
			_ = cmd.Wait()
		})
		return cmd
	}

	first := run()
	eventually(t, "requests in flight", func() bool { return hanging.Load() == 4 })
	if err := first.Process.Kill(); err != nil { // no shutdown, no cleanup
		t.Fatal(err)
	}
	_ = first.Wait()
	if n := db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE status = 'IN_FLIGHT'"); n != 4 {
		t.Fatalf("%d rows left in flight by the killed process", n)
	}
	hang.Store(false)

	run()
	eventually(t, "all deliveries", func() bool { return delivered(t, db) == events })

	mu.Lock()
	defer mu.Unlock()
	if len(acknowledged) != events {
		t.Fatalf("%d of %d events acknowledged", len(acknowledged), events)
	}
}

func TestLeaseMustOutliveTheSend(t *testing.T) {
	cfg := fastConfig()
	cfg.SendTimeout = cfg.Lease

	if _, err := dispatcher.New(nil, &http.Client{}, cfg, slog.Default()); err == nil {
		t.Fatal("a send that can outlast its lease lets a second dispatcher send at the same time")
	}
}
