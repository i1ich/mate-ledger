# mate-ledger

> A learning project: a simulated payments core. It does not process real money.

[![CI](https://github.com/i1ich/mate-ledger/actions/workflows/ci.yml/badge.svg)](https://github.com/i1ich/mate-ledger/actions/workflows/ci.yml)

Payments core built from scratch: double-entry ledger, idempotent payment API, signed webhooks
with retries, simulated ACH rail and bank reconciliation. Java 21, Spring Boot, PostgreSQL, Go.

A customer tops up a wallet by bank transfer, pays a merchant, and the merchant withdraws the
money. Every movement is recorded in a double-entry ledger and checked against a bank statement.

## Run it

With Docker (with Compose), Go and make:

```bash
git clone https://github.com/i1ich/mate-ledger.git
cd mate-ledger
make demo
```

`make demo` starts the stack, runs the whole story and prints the balances and the one
reconciliation break it planted. `make down` stops everything.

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
  C -->|batch CSV| B[bank-sim<br/>Go CLI]
  B -->|results CSV + statement CSV| C
```

Only the `ledger` package writes postings. Money is `BIGINT` minor units plus a currency code;
balances are always calculated from postings.

## Ledger

Postings carry a signed amount (debit +, credit -). PostgreSQL itself rejects an entry that does
not sum to zero, any `UPDATE`/`DELETE` on the journal, and a second entry for the same business
event.

| Event | Debit | Credit |
|---|---|---|
| Deposit submitted, 100 | `ACH_RECEIVABLE` 100 | `CUSTOMER_PENDING` 100 |
| Deposit settled: cash | `BANK_CASH` 100 | `ACH_RECEIVABLE` 100 |
| Deposit settled: funds released | `CUSTOMER_PENDING` 100 | `CUSTOMER_AVAILABLE` 100 |
| Deposit returned before settlement | `CUSTOMER_PENDING` 100 | `ACH_RECEIVABLE` 100 |
| Deposit returned after settlement | `CUSTOMER_AVAILABLE` 100 | `BANK_CASH` 100 |
| Authorize 100 | `CUSTOMER_AVAILABLE` 100 | `CUSTOMER_HELD` 100 |
| Void (or release the uncaptured part) | `CUSTOMER_HELD` 100 | `CUSTOMER_AVAILABLE` 100 |
| Capture 100, fee 2 | `CUSTOMER_HELD` 100 | `MERCHANT_PAYABLE` 98 + `FEE_REVENUE` 2 |
| Refund 100 (fee is kept) | `MERCHANT_PAYABLE` 100 | `CUSTOMER_AVAILABLE` 100 |
| Payout submitted 98 | `MERCHANT_PAYABLE` 98 | `PAYOUT_IN_TRANSIT` 98 |
| Payout settled 98 | `PAYOUT_IN_TRANSIT` 98 | `BANK_CASH` 98 |
| Payout returned before settlement | `PAYOUT_IN_TRANSIT` 98 | `MERCHANT_PAYABLE` 98 |
| Payout returned after settlement | `BANK_CASH` 98 | `MERCHANT_PAYABLE` 98 |

A deposit returned after the money was spent leaves the wallet negative: it is posted anyway and
the customer becomes `RESTRICTED`.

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
`outbox_event` row in the same transaction. Exact rules, known
divergences and open questions: [docs/spec.md](docs/spec.md); reasons:
[docs/design.md](docs/design.md); API contract: [api/openapi.yaml](api/openapi.yaml).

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

## Bank files and reconciliation

Deposits and payouts wait as pending until the bank answers. `POST /internal/ach/batches` writes
the batch CSV, `bank-sim` returns a results file and a statement, and core loads both
idempotently. `POST /internal/recon/runs?date=` then matches the statement to the `BANK_CASH`
postings and reports `MISSING_IN_BANK`, `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH` or `DUPLICATE`.
`bank-sim --inject <type>` produces each of them on demand.

## Development

```bash
make test    # Java tests against real PostgreSQL (JDK 21; Testcontainers needs Docker)
make go-test # Go tests with the race detector (Go and gcc; also needs Docker)
make e2e     # whole stack: a webhook arrives, each injected bank error is one break
```

Ports are `MATE_DB_PORT` (5432), `MATE_CORE_PORT` (8080), `MATE_SINK_PORT` (8090) and
`MATE_METRICS_PORT` (9100). Metrics, logs and what to do when something breaks:
[docs/runbook.md](docs/runbook.md).

## Failure scenarios and their tests

| Scenario | What happens | Test |
|---|---|---|
| Unbalanced entry, update, duplicate reference | PostgreSQL refuses it | `LedgerConstraintsTest` |
| Duplicate request | the stored response is returned, money moves once | `IdempotencyTest` |
| Double spend | 20 parallel payments against money for 10: exactly 10 succeed | `ConcurrentAuthorizationTest` |
| Event lost on rollback or doubled by retries | one event per committed change | `OutboxTest` |
| Dispatcher killed mid-send, two at once | the lease expires and the event is sent again | `go/internal/dispatcher/delivery_test.go` |
| Merchant down | backoff, dead letter, replay | `go/internal/dispatcher/retry_test.go` |
| Forged or replayed webhook, secret rotation | signature check fails | `go/internal/signature`, `go/internal/sink` |
| Endpoint redirecting or pointing into the private network | refused | `go/internal/dispatcher/safety_test.go` |
| Late return | the wallet goes negative, the customer is restricted | `BankFileLoadingTest` |
| Same bank file loaded twice | nothing changes | `BankFileLoadingTest` |
| Reconciliation break | each kind is exactly one break | `ReconciliationTest`, `go/e2e/recon_test.go` |

## What I would change for production

- **Balances:** summing all postings gets slower for ever; add balance snapshots, verified against
  the journal.
- **Secrets and keys:** webhook secrets and bank account numbers are stored in plain text; encrypt
  them with a KMS. One static `/internal` key becomes per-operator identities with an audit trail.
- **Bank connection:** real files (NACHA) over SFTP, scheduled, with alerts for a file that did not
  arrive; matching across dates for movements the bank books a day late.
- **Corrections:** an approved, four-eyes endpoint for reversing entries, and a way to lift a
  customer restriction.
- **Operations:** the idempotency key cleanup job, retries that survive hours of merchant downtime,
  HTTPS-only endpoints, metrics and `/internal` on a management network, alerting on the gauges.
- **Scale:** a partitioned outbox and journal; a queue if polling the database stops being enough.

## License

[MIT](LICENSE)
