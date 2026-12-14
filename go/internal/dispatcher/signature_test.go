package dispatcher_test

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/signature"
)

// sentRequest delivers one event to an endpoint in the given rotation state and returns what
// arrived.
func sentRequest(t *testing.T, previousExpiresAt string) (header string, body []byte) {
	t.Helper()
	db, store := newStore(t)
	type request struct {
		header string
		body   []byte
	}
	got := make(chan request, 10)
	sink := httptest.NewServer(http.HandlerFunc(func(_ http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		got <- request{r.Header.Get(signature.HeaderName), body}
	}))
	t.Cleanup(sink.Close)
	merchant := db.Merchant(t)
	endpoint := db.Endpoint(t, merchant, sink.URL)
	if previousExpiresAt != "" {
		db.Exec(t, "UPDATE core.webhook_endpoint SET previous_secret = 'whsec_old', "+
			"previous_secret_expires_at = "+previousExpiresAt+" WHERE id = $1", endpoint)
	}
	db.Event(t, merchant)

	start(t, store, &http.Client{}, fastConfig())
	select {
	case r := <-got:
		return r.header, r.body
	case <-time.After(30 * time.Second):
		t.Fatal("nothing arrived")
		return "", nil
	}
}

func verifies(header string, body []byte, secret string) bool {
	return signature.Verify(header, body, secret, time.Now()) == nil
}

func TestDeliveryIsSigned(t *testing.T) {
	header, body := sentRequest(t, "")

	if !verifies(header, body, "whsec_test") || strings.Count(header, "v1=") != 1 {
		t.Fatalf("header %q does not verify", header)
	}
}

func TestDuringRotationBothSecretsVerify(t *testing.T) {
	header, body := sentRequest(t, "now() + interval '23 hours'")

	if !verifies(header, body, "whsec_test") || !verifies(header, body, "whsec_old") {
		t.Fatalf("header %q must verify with both secrets", header)
	}
}

func TestAfterTheRotationWindowOnlyTheNewSecretIsSent(t *testing.T) {
	header, body := sentRequest(t, "now() - interval '1 second'")

	if !verifies(header, body, "whsec_test") || verifies(header, body, "whsec_old") ||
		strings.Count(header, "v1=") != 1 {
		t.Fatalf("header %q must carry only the new signature", header)
	}
}
