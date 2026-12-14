package signature_test

import (
	"strings"
	"testing"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/signature"
)

const (
	secret = "whsec_test_secret"
	old    = "whsec_old_secret"
	body   = `{"id":"e1","type":"payment.captured"}`

	// Computed independently: printf '%s' '<t>.<body>' | openssl dgst -sha256 -hmac <secret>
	mac    = "11f406164f6d736fa4080ec6af2462b5febbb4b6f4a06c94cd1e3b72a8a50748"
	oldMAC = "c5cdf446a7f98dcd530d2e7c14bc9ff7154abf4ee0a2255d85204db8a3b26c94"
)

var at = time.Unix(1765713600, 0)

func TestKnownAnswer(t *testing.T) {
	got := signature.Header(at, []byte(body), secret)

	if want := "t=1765713600,v1=" + mac; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}
}

func TestOneSignaturePerSecret(t *testing.T) {
	got := signature.Header(at, []byte(body), secret, old)

	if want := "t=1765713600,v1=" + mac + ",v1=" + oldMAC; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}
	for _, s := range []string{secret, old} {
		if err := signature.Verify(got, []byte(body), s, at); err != nil {
			t.Errorf("%s: %v", s, err)
		}
	}
}

func TestVerifyToleratesFiveMinutesOfClockDifference(t *testing.T) {
	header := signature.Header(at, []byte(body), secret)

	for _, now := range []time.Time{at.Add(5 * time.Minute), at.Add(-5 * time.Minute)} {
		if err := signature.Verify(header, []byte(body), secret, now); err != nil {
			t.Errorf("%s: %v", now.Sub(at), err)
		}
	}
}

func TestVerifyRejects(t *testing.T) {
	header := signature.Header(at, []byte(body), secret)
	for name, c := range map[string]struct {
		header, body, secret string
		now                  time.Time
	}{
		"tampered body":   {header, strings.Replace(body, "e1", "e2", 1), secret, at},
		"old timestamp":   {header, body, secret, at.Add(5*time.Minute + time.Second)},
		"future":          {header, body, secret, at.Add(-5*time.Minute - time.Second)},
		"moved timestamp": {strings.Replace(header, "1765713600", "1765713900", 1), body, secret, at},
		"wrong secret":    {header, body, old, at},
		"empty secret":    {header, body, "", at},
		"no header":       {"", body, secret, at},
		"no timestamp":    {"v1=" + mac, body, secret, at},
		"no signature":    {"t=1765713600", body, secret, at},
		"not hex":         {"t=1765713600,v1=zz", body, secret, at},
	} {
		if err := signature.Verify(c.header, []byte(c.body), c.secret, c.now); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}
