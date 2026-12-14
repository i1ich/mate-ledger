package dispatcher_test

import (
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/testdb"
)

// failedWith waits for the first failed attempt and checks what was recorded about it.
func failedWith(t *testing.T, db *testdb.DB, reason string) {
	t.Helper()
	eventually(t, "a failure mentioning "+reason, func() bool {
		return db.Count(t, `SELECT count(*) FROM webhooks.delivery
			WHERE status <> 'DELIVERED' AND last_error LIKE '%' || $1 || '%'`, reason) == 1
	})
}

func TestRedirectIsAFailedAttemptAndNotFollowed(t *testing.T) {
	db, store := newStore(t)
	var followed atomic.Int64
	target := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { followed.Add(1) }))
	defer target.Close()
	redirecting := httptest.NewServer(http.RedirectHandler(target.URL, http.StatusTemporaryRedirect))
	defer redirecting.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, redirecting.URL)
	db.Event(t, merchant)

	start(t, store, dispatcher.NewClient(true), fastConfig())

	failedWith(t, db, "redirect")
	if followed.Load() != 0 {
		t.Fatal("the redirect was followed")
	}
}

func TestNameResolvingToLoopbackIsRefusedUnlessAllowed(t *testing.T) {
	for name, allowPrivate := range map[string]bool{"refused": false, "allowed": true} {
		t.Run(name, func(t *testing.T) {
			db, store := newStore(t)
			var received atomic.Int64
			sink := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { received.Add(1) }))
			defer sink.Close()
			merchant := db.Merchant(t)
			// A name, not an address: only a check made on the resolved address can catch it.
			db.Endpoint(t, merchant, strings.Replace(sink.URL, "127.0.0.1", "localhost", 1))
			db.Event(t, merchant)

			start(t, store, dispatcher.NewClient(allowPrivate), fastConfig())

			if allowPrivate {
				eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
				return
			}
			failedWith(t, db, "not a public address")
			if received.Load() != 0 {
				t.Fatal("the request reached a loopback server")
			}
		})
	}
}

// The refusal happens before connecting, so none of these needs a network.
func TestPrivateAndSpecialAddressesAreRefused(t *testing.T) {
	client := dispatcher.NewClient(false)
	for _, host := range []string{
		"10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.1", "127.0.0.1", "127.1.2.3",
		"169.254.169.254", "0.0.0.0", "100.100.100.200", "224.0.0.1", "255.255.255.255",
		"[::1]", "[::]", "[fc00::1]", "[fd00:ec2::254]", "[fe80::1]", "[::ffff:127.0.0.1]",
		"[::ffff:169.254.169.254]", "[64:ff9b::a9fe:a9fe]",
	} {
		resp, err := client.Get("http://" + host + ":9/")
		if err == nil {
			resp.Body.Close()
		}
		if !errors.Is(err, dispatcher.ErrForbiddenAddress) {
			t.Errorf("%s: %v", host, err)
		}
	}
}

// An endpoint must not be able to hold a worker by answering without end.
func TestOnlyABoundedPartOfTheResponseIsRead(t *testing.T) {
	db, store := newStore(t)
	sink := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		chunk := make([]byte, 32<<10)
		for {
			if _, err := w.Write(chunk); err != nil {
				return
			}
		}
	}))
	defer sink.Close()
	merchant := db.Merchant(t)
	db.Endpoint(t, merchant, sink.URL)
	db.Event(t, merchant)

	start(t, store, dispatcher.NewClient(true), fastConfig())

	eventually(t, "delivery", func() bool { return delivered(t, db) == 1 })
}
