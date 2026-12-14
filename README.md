# mate-ledger

> A learning project: a simulated payments core. It does not process real money.

Payments core built from scratch: double-entry ledger, idempotent payment API, signed webhooks
with retries, simulated ACH rail and bank reconciliation. Java 21, Spring Boot, PostgreSQL, Go.

**Status:** v0.2: ledger, payment API, idempotency, transactional outbox, and signed webhooks with
retries in Go. The ACH rail and reconciliation are next. See [PLAN.md](PLAN.md) for the design and
[docs/roadmap.md](docs/roadmap.md) for the build order and acceptance criteria.

## What it proves

1. Money is never created or lost: every journal entry sums to zero.
2. A retried request never moves money twice.
3. Two parallel payments cannot spend the same balance.
4. A merchant outage does not lose webhooks.
5. Differences between the ledger and the bank are found and explained.

## Architecture

```mermaid
flowchart LR
  M[Merchant client] -->|REST + Idempotency-Key| C[core<br/>Java, Spring Boot]
  C --> DB[(PostgreSQL)]
  DB -->|outbox, read-only| W[webhook-dispatcher<br/>Go]
  W -->|signed POST| S[webhook-sink<br/>demo merchant]
```

Only the `ledger` package writes postings. Money is `BIGINT` minor units plus a currency code;
balances are always calculated from postings.

## Ledger

Postings carry a signed amount (debit +, credit -). PostgreSQL itself rejects an entry that does
not sum to zero, any `UPDATE`/`DELETE` on the journal, and a second entry for the same business
event.

| Event | Debit | Credit |
|---|---|---|
| Authorize 100 | `CUSTOMER_AVAILABLE` 100 | `CUSTOMER_HELD` 100 |
| Void | `CUSTOMER_HELD` 100 | `CUSTOMER_AVAILABLE` 100 |
| Capture 100, fee 2 | `CUSTOMER_HELD` 100 | `MERCHANT_PAYABLE` 98 + `FEE_REVENUE` 2 |
| Refund 100 (fee is kept) | `MERCHANT_PAYABLE` 100 | `CUSTOMER_AVAILABLE` 100 |

Deposits and payouts (ACH) are planned; the full table is in [PLAN.md](PLAN.md) section 5.

## Payment states

```mermaid
stateDiagram-v2
  [*] --> CREATED
  CREATED --> AUTHORIZED
  CREATED --> DECLINED
  AUTHORIZED --> CAPTURED
  AUTHORIZED --> VOIDED
  CAPTURED --> PARTIALLY_REFUNDED
  CAPTURED --> REFUNDED
  PARTIALLY_REFUNDED --> REFUNDED
```

Every `POST /v1/...` needs an `Idempotency-Key` header. The same key with the same body returns
the stored response; with a different body it returns 422. Each state change writes one
`outbox_event` row in the same transaction. Details: [docs/design.md](docs/design.md), API
contract: [api/openapi.yaml](api/openapi.yaml).

## Webhooks

Register a URL with `POST /v1/webhook-endpoints` and keep the `secret` from the response. Every
state change of your payments arrives as a `POST` with
`{"id", "type", "created_at", "data"}`.

- **At least once, unordered.** Deduplicate by `id`.
- **Retries.** Anything but a 2xx is retried with exponential backoff and full jitter. After 8
  attempts the delivery is `DEAD`; replay it with
  `docker compose run --rm webhook-dispatcher replay <delivery id>`.
- **No redirects, public addresses only** (`--allow-private` lifts the second for local use).

### Verifying the signature

`Mate-Signature: t=<unix seconds>,v1=<hex>` is HMAC-SHA256 over `<t>.<raw body>`. For 24 hours
after `rotate-secret` there are two `v1` values, and either may match.

```python
import hashlib, hmac, time

def verify(header: str, body: bytes, secret: str, tolerance: int = 300) -> bool:
    parts = [item.split("=", 1) for item in header.split(",")]
    t = next(value for key, value in parts if key == "t")
    if abs(time.time() - int(t)) > tolerance:
        return False
    expected = hmac.new(secret.encode(), t.encode() + b"." + body, hashlib.sha256).hexdigest()
    return any(key == "v1" and hmac.compare_digest(value, expected) for key, value in parts)
```

Use the raw bytes of the body, before any JSON parsing.

## Run locally

```bash
make db-up   # PostgreSQL 17 in Docker
make test    # Java tests against real PostgreSQL (Testcontainers, needs Docker)
make go-test # Go tests with the race detector (Go and gcc; also needs Docker)
make e2e     # start the whole stack, capture a payment, expect the webhook at the sink
```

Ports are `MATE_DB_PORT` (5432), `MATE_CORE_PORT` (8080) and `MATE_SINK_PORT` (8090).

## Failure scenarios and their tests

| Scenario | Test |
|---|---|
| Unbalanced entry, update, duplicate reference | `LedgerConstraintsTest` |
| Duplicate request | `IdempotencyTest` |
| Double spend | `ConcurrentAuthorizationTest` |
| Event lost on rollback / duplicated by retries | `OutboxTest` |
| Dispatcher killed mid-send, two dispatchers at once | `go/internal/dispatcher` tests |
| Merchant down for longer (backoff, dead letters, replay) | `go/internal/dispatcher/retry_test.go` |
| Forged or replayed webhook, secret rotation | `go/internal/signature`, `go/internal/sink` |
| Endpoint redirecting or pointing into the private network | `go/internal/dispatcher/safety_test.go` |
| Late return, reconciliation break | planned (steps 15-18) |

## License

[MIT](LICENSE)
