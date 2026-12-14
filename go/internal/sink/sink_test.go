package sink_test

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/signature"
	"github.com/i1ich/mate-ledger/go/internal/sink"
)

func start(t *testing.T, mode sink.Mode) *httptest.Server {
	t.Helper()
	s := sink.New(mode, slog.New(slog.NewTextHandler(io.Discard, nil)))
	srv := httptest.NewServer(s)
	t.Cleanup(srv.Close)
	return srv
}

func deliver(t *testing.T, url string) (int, error) {
	t.Helper()
	resp, err := http.Post(url+"/webhooks", "application/json", strings.NewReader(`{"id":"e1","type":"payment.captured"}`))
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()
	return resp.StatusCode, nil
}

func received(t *testing.T, url string) []sink.Received {
	t.Helper()
	resp, err := http.Get(url + "/admin/received")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out []sink.Received
	if err := json.NewDecoder(resp.Body).Decode(&out); err != nil {
		t.Fatal(err)
	}
	return out
}

func TestHealthySinkAcceptsAndRecordsTheEvent(t *testing.T) {
	srv := start(t, sink.Mode{})

	status, err := deliver(t, srv.URL)
	if err != nil || status != http.StatusOK {
		t.Fatalf("status %d, err %v", status, err)
	}
	got := received(t, srv.URL)
	if len(got) != 1 || got[0].Status != http.StatusOK || !strings.Contains(got[0].Body, `"payment.captured"`) {
		t.Fatalf("received %+v", got)
	}
}

func TestSinkReturnsTheConfiguredFailureCode(t *testing.T) {
	srv := start(t, sink.Mode{FailRate: 1, FailStatus: http.StatusTooManyRequests})

	status, err := deliver(t, srv.URL)
	if err != nil || status != http.StatusTooManyRequests {
		t.Fatalf("status %d, err %v", status, err)
	}
	if got := received(t, srv.URL); len(got) != 1 || got[0].Status != http.StatusTooManyRequests {
		t.Fatalf("received %+v", got)
	}
}

func TestFailureStatusDefaultsTo500(t *testing.T) {
	srv := start(t, sink.Mode{FailRate: 1})

	if status, _ := deliver(t, srv.URL); status != http.StatusInternalServerError {
		t.Fatalf("status %d", status)
	}
}

func TestDownSinkDropsTheConnection(t *testing.T) {
	srv := start(t, sink.Mode{Down: true})

	if status, err := deliver(t, srv.URL); err == nil {
		t.Fatalf("expected a transport error, got status %d", status)
	}
}

func TestSlowSinkAnswersAfterTheDelay(t *testing.T) {
	srv := start(t, sink.Mode{Slow: 100 * time.Millisecond})

	began := time.Now()
	status, err := deliver(t, srv.URL)
	if err != nil || status != http.StatusOK {
		t.Fatalf("status %d, err %v", status, err)
	}
	if time.Since(began) < 100*time.Millisecond {
		t.Fatal("answered before the delay")
	}
}

func TestModeCanBeChangedAtRuntime(t *testing.T) {
	srv := start(t, sink.Mode{})

	req, err := http.NewRequest(http.MethodPut, srv.URL+"/admin/mode",
		strings.NewReader(`{"fail_rate":1,"fail_status":503}`))
	if err != nil {
		t.Fatal(err)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("mode change: %d", resp.StatusCode)
	}

	if status, _ := deliver(t, srv.URL); status != http.StatusServiceUnavailable {
		t.Fatalf("status %d", status)
	}
}

func TestInvalidModeIsRejected(t *testing.T) {
	srv := start(t, sink.Mode{})

	for _, body := range []string{`{"fail_rate":2}`, `{"fail_status":99}`, `{"slow_ms":-1}`, `nope`} {
		req, _ := http.NewRequest(http.MethodPut, srv.URL+"/admin/mode", strings.NewReader(body))
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusBadRequest {
			t.Errorf("%s: status %d", body, resp.StatusCode)
		}
	}
}

func deliverSigned(t *testing.T, url, header, body string) int {
	t.Helper()
	req, err := http.NewRequest(http.MethodPost, url+"/webhooks", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set(signature.HeaderName, header)
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	return resp.StatusCode
}

func TestSinkWithASecretRejectsBadSignatures(t *testing.T) {
	srv := start(t, sink.Mode{})
	req, _ := http.NewRequest(http.MethodPut, srv.URL+"/admin/secrets",
		strings.NewReader(`{"secrets":["whsec_other","whsec_sink"]}`))
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("setting secrets: %d", resp.StatusCode)
	}
	const body = `{"id":"e1"}`
	signed := func(at time.Time) string { return signature.Header(at, []byte(body), "whsec_sink") }

	for name, c := range map[string]struct {
		header, body string
		want         int
	}{
		"genuine":  {signed(time.Now()), body, http.StatusOK},
		"tampered": {signed(time.Now()), `{"id":"e2"}`, http.StatusUnauthorized},
		"old":      {signed(time.Now().Add(-10 * time.Minute)), body, http.StatusUnauthorized},
		"unsigned": {"", body, http.StatusUnauthorized},
	} {
		if got := deliverSigned(t, srv.URL, c.header, c.body); got != c.want {
			t.Errorf("%s: status %d, want %d", name, got, c.want)
		}
	}
}
