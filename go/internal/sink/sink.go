// Package sink is a demo merchant: an HTTP server that records the webhooks it receives and can
// be told to fail, so that the dispatcher's delivery guarantees can be exercised on demand.
package sink

import (
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"slices"
	"sync"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/signature"
)

const (
	maxBody = 1 << 20
	// keep bounds the memory of a long-running sink; older requests are forgotten.
	keep = 1000
)

// Mode says how the sink misbehaves. The zero value accepts everything.
type Mode struct {
	// Down drops the connection without any response.
	Down bool
	// FailRate is the share of requests (0..1) answered with FailStatus.
	FailRate float64
	// FailStatus is the status of a failed request; 0 means 500.
	FailStatus int
	// Slow delays every answer.
	Slow time.Duration
}

// Validate reports whether the mode can be applied.
func (m Mode) Validate() error {
	switch {
	case m.FailRate < 0 || m.FailRate > 1:
		return errors.New("fail rate must be between 0 and 1")
	case m.FailStatus != 0 && (m.FailStatus < 100 || m.FailStatus > 599):
		return errors.New("fail status must be an HTTP status code")
	case m.Slow < 0:
		return errors.New("delay must not be negative")
	}
	return nil
}

// Received is one webhook request as the sink saw it.
type Received struct {
	At     time.Time   `json:"at"`
	Header http.Header `json:"header"`
	Body   string      `json:"body"`
	// Status is what the sink answered; 0 if it dropped the connection.
	Status int `json:"status"`
}

// Sink handles POST /webhooks and the /admin endpoints. Once it has secrets it answers 401 to
// anything not signed with one of them.
type Sink struct {
	log *slog.Logger
	mux *http.ServeMux

	mu       sync.Mutex
	mode     Mode
	secrets  []string
	received []Received
}

// New returns a sink that starts in the given mode.
func New(mode Mode, log *slog.Logger) *Sink {
	s := &Sink{log: log, mode: mode, mux: http.NewServeMux()}
	s.mux.HandleFunc("POST /webhooks", s.webhook)
	s.mux.HandleFunc("PUT /admin/mode", s.setMode)
	s.mux.HandleFunc("PUT /admin/secrets", s.setSecrets)
	s.mux.HandleFunc("GET /admin/received", s.list)
	return s
}

func (s *Sink) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	s.mux.ServeHTTP(w, r)
}

func (s *Sink) webhook(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	if err != nil {
		http.Error(w, "cannot read body", http.StatusBadRequest)
		return
	}

	s.mu.Lock()
	mode, secrets := s.mode, s.secrets
	s.mu.Unlock()

	if mode.Slow > 0 {
		select {
		case <-time.After(mode.Slow):
		case <-r.Context().Done(): // the sender gave up
			return
		}
	}

	status := http.StatusOK
	switch {
	case mode.Down:
		status = 0
	case rand.Float64() < mode.FailRate:
		status = mode.FailStatus
		if status == 0 {
			status = http.StatusInternalServerError
		}
	case !signed(r.Header.Get(signature.HeaderName), body, secrets):
		status = http.StatusUnauthorized
	}
	s.record(Received{At: time.Now().UTC(), Header: r.Header.Clone(), Body: string(body), Status: status})
	s.log.Info("webhook received", "status", status, "body", string(body))

	if status == 0 {
		panic(http.ErrAbortHandler) // close the connection, as a dead server would
	}
	w.WriteHeader(status)
}

// signed accepts everything while the sink has no secret.
func signed(header string, body []byte, secrets []string) bool {
	return len(secrets) == 0 || slices.ContainsFunc(secrets, func(secret string) bool {
		return signature.Verify(header, body, secret, time.Now()) == nil
	})
}

// SetSecrets makes the sink verify signatures against any of the secrets; none turns it off.
func (s *Sink) SetSecrets(secrets ...string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.secrets = secrets
}

func (s *Sink) setSecrets(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Secrets []string `json:"secrets"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBody))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&in); err != nil {
		http.Error(w, "invalid JSON: "+err.Error(), http.StatusBadRequest)
		return
	}
	s.SetSecrets(in.Secrets...)
	w.WriteHeader(http.StatusNoContent)
}

// SetMode changes how the sink misbehaves.
func (s *Sink) SetMode(mode Mode) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.mode = mode
}

// Received returns the requests seen so far, oldest first.
func (s *Sink) Received() []Received {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]Received{}, s.received...)
}

func (s *Sink) record(r Received) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.received = append(s.received, r)
	if len(s.received) > keep {
		s.received = s.received[len(s.received)-keep:]
	}
}

func (s *Sink) setMode(w http.ResponseWriter, r *http.Request) {
	var in struct {
		Down       bool    `json:"down"`
		FailRate   float64 `json:"fail_rate"`
		FailStatus int     `json:"fail_status"`
		SlowMS     int64   `json:"slow_ms"`
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, maxBody))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&in); err != nil {
		http.Error(w, "invalid JSON: "+err.Error(), http.StatusBadRequest)
		return
	}
	mode := Mode{
		Down:       in.Down,
		FailRate:   in.FailRate,
		FailStatus: in.FailStatus,
		Slow:       time.Duration(in.SlowMS) * time.Millisecond,
	}
	if err := mode.Validate(); err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	s.SetMode(mode)
	w.WriteHeader(http.StatusNoContent)
}

func (s *Sink) list(w http.ResponseWriter, _ *http.Request) {
	out := s.Received()
	w.Header().Set("Content-Type", "application/json")
	if err := json.NewEncoder(w).Encode(out); err != nil {
		s.log.Warn("cannot write the received list", "error", err)
	}
}
