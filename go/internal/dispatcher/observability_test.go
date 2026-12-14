package dispatcher_test

import (
	"bytes"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/sink"
)

type lockedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *lockedBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *lockedBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func TestCorrelationIDReachesTheMerchantAndTheLog(t *testing.T) {
	db, store, demo := merchantAt(t, sink.Mode{})
	db.Exec(t, `UPDATE core.outbox_event SET payload = payload || '{"correlation_id": "req-42"}'`)
	logs := &lockedBuffer{}
	d, err := dispatcher.New(store, http.DefaultClient, fastConfig(), slog.New(slog.NewJSONHandler(logs, nil)))
	if err != nil {
		t.Fatal(err)
	}
	stop := run(t, d)

	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
	stop()

	if got := demo.Received()[0].Header.Get("X-Correlation-Id"); got != "req-42" {
		t.Errorf("header: %q", got)
	}
	if !strings.Contains(logs.String(), `"correlation_id":"req-42"`) {
		t.Errorf("log:\n%s", logs)
	}
}

func TestMetricsCountFailedAttemptsAndDeadDeliveries(t *testing.T) {
	db, store, _ := merchantAt(t, sink.Mode{FailRate: 1})
	cfg := fastConfig()
	cfg.MaxAttempts = 3
	d, err := dispatcher.New(store, http.DefaultClient, cfg, slog.New(slog.NewTextHandler(io.Discard, nil)))
	if err != nil {
		t.Fatal(err)
	}
	stop := run(t, d)
	eventually(t, "a dead delivery", func() bool {
		return db.Count(t, "SELECT count(*) FROM webhooks.delivery WHERE status = 'DEAD'") == 1
	})
	stop()

	recorder := httptest.NewRecorder()
	d.Metrics().ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/metrics", nil))
	body := recorder.Body.String()
	for _, want := range []string{"\nwebhook_deliveries_failed_total 3\n", "\nwebhook_deliveries_dead 1\n"} {
		if !strings.Contains("\n"+body, want) {
			t.Errorf("no %q in:\n%s", strings.TrimSpace(want), body)
		}
	}
}
