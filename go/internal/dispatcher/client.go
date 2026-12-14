package dispatcher

import (
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"slices"
	"syscall"
	"time"
)

// Endpoint URLs are chosen by merchants, so the dispatcher must not become their way into the
// network it runs in (server-side request forgery).

var (
	// ErrForbiddenAddress is returned for a connection to an address that is not public.
	ErrForbiddenAddress = errors.New("endpoint is not a public address")
	errRedirect         = errors.New("redirect refused")
)

// special lists ranges that the netip predicates count as ordinary unicast although they do not
// lead to a public host, or lead through a translator to any IPv4 address, private ones included.
var special = []netip.Prefix{
	netip.MustParsePrefix("0.0.0.0/8"),      // "this network"
	netip.MustParsePrefix("100.64.0.0/10"),  // carrier-grade NAT, also used for cloud metadata
	netip.MustParsePrefix("198.18.0.0/15"),  // benchmarking
	netip.MustParsePrefix("240.0.0.0/4"),    // reserved
	netip.MustParsePrefix("::/96"),          // IPv4-compatible, deprecated
	netip.MustParsePrefix("64:ff9b::/96"),   // NAT64
	netip.MustParsePrefix("64:ff9b:1::/48"), // local NAT64
	netip.MustParsePrefix("2002::/16"),      // 6to4
}

func public(a netip.Addr) bool {
	a = a.Unmap().WithZone("")
	// Global unicast already excludes unspecified, loopback, link-local, multicast and broadcast.
	// Private is 10/8, 172.16/12, 192.168/16 and fc00::/7.
	return a.IsGlobalUnicast() && !a.IsPrivate() &&
		!slices.ContainsFunc(special, func(p netip.Prefix) bool { return p.Contains(a) })
}

// refuseNonPublic runs after the name has been resolved and before the connection is made, on the
// very address that will be connected to. Checking the URL beforehand would not be enough: a name
// can resolve to something else the second time (DNS rebinding).
func refuseNonPublic(_, address string, _ syscall.RawConn) error {
	target, err := netip.ParseAddrPort(address)
	if err != nil {
		return fmt.Errorf("%w: %s", ErrForbiddenAddress, address)
	}
	if !public(target.Addr()) {
		return fmt.Errorf("%w: %s", ErrForbiddenAddress, target.Addr())
	}
	return nil
}

// NewClient returns the HTTP client to send webhooks with: it follows no redirects and, unless
// allowPrivate is set (local development), connects to public addresses only.
func NewClient(allowPrivate bool) *http.Client {
	dialer := &net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}
	if !allowPrivate {
		dialer.Control = refuseNonPublic
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.DialContext = dialer.DialContext
	// Through a proxy the dialer would see only the proxy's address, and the check would be void.
	transport.Proxy = nil
	transport.MaxResponseHeaderBytes = maxResponse
	return &http.Client{
		Transport:     transport,
		CheckRedirect: func(*http.Request, []*http.Request) error { return errRedirect },
	}
}
