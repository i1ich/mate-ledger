// Package signature is the Mate-Signature webhook header, "t=<unix>,v1=<hex>": an HMAC-SHA256
// over "<t>.<raw body>". The timestamp is signed, so an old request cannot be replayed later with
// a fresh one. While a secret is being rotated the header carries one v1 per secret.
package signature

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strconv"
	"strings"
	"time"
)

const (
	// HeaderName is the request header that carries the signature.
	HeaderName = "Mate-Signature"
	// Tolerance is how far the signed timestamp may be from the receiver's clock.
	Tolerance = 5 * time.Minute
)

func sum(secret, timestamp string, body []byte) []byte {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(timestamp))
	mac.Write([]byte{'.'})
	mac.Write(body)
	return mac.Sum(nil)
}

// Header signs body as sent at the given time, once with each secret.
func Header(at time.Time, body []byte, secrets ...string) string {
	t := strconv.FormatInt(at.Unix(), 10)
	var h strings.Builder
	h.WriteString("t=" + t)
	for _, s := range secrets {
		h.WriteString(",v1=" + hex.EncodeToString(sum(s, t, body)))
	}
	return h.String()
}

// Verify checks that one of the header's signatures was made with secret over exactly this body,
// and that it was made within Tolerance of now.
func Verify(header string, body []byte, secret string, now time.Time) error {
	var timestamp string
	var signatures [][]byte
	for part := range strings.SplitSeq(header, ",") {
		key, value, _ := strings.Cut(part, "=")
		switch key {
		case "t":
			timestamp = value
		case "v1":
			if mac, err := hex.DecodeString(value); err == nil {
				signatures = append(signatures, mac)
			}
		}
	}
	seconds, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil {
		return errors.New("signature header has no timestamp")
	}
	if secret == "" {
		return errors.New("no secret to verify with")
	}
	want := sum(secret, timestamp, body)
	for _, got := range signatures {
		if hmac.Equal(got, want) { // constant time
			if age := now.Sub(time.Unix(seconds, 0)); age > Tolerance || age < -Tolerance {
				return errors.New("timestamp is outside the tolerance")
			}
			return nil
		}
	}
	return errors.New("no signature matches")
}
