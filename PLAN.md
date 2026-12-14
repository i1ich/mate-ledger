# mate-ledger: project plan

## 1. Repository

| Field | Value |
|---|---|
| Name | `mate-ledger` |
| URL | `github.com/i1ich/mate-ledger` |
| Visibility | Public |
| Description (GitHub "About") | Payments core built from scratch: double-entry ledger, idempotent payment API, signed webhooks with retries, simulated ACH rail and bank reconciliation. Java 21, Spring Boot, PostgreSQL, Go. |
| Topics | `payments` `ledger` `double-entry` `fintech` `idempotency` `webhooks` `reconciliation` `outbox-pattern` `java` `spring-boot` `postgresql` `golang` `testcontainers` |

```bash
gh repo create i1ich/mate-ledger --public --clone \
  --description "Payments core built from scratch: double-entry ledger, idempotent payment API, signed webhooks with retries, simulated ACH rail and bank reconciliation. Java 21, Spring Boot, PostgreSQL, Go."
cd mate-ledger
gh repo edit --add-topic payments,ledger,double-entry,fintech,idempotency,webhooks,reconciliation,outbox-pattern,java,spring-boot,postgresql,golang,testcontainers
```

Save this file in the repo root as `PLAN.md`.

## 2. What we are building

A small payments platform. A customer tops up a wallet by bank transfer, pays a merchant, and the merchant withdraws the money. Every movement is recorded in a double-entry ledger and checked against a bank statement.

**The repo must prove five things:**

1. Money is never created or lost: every journal entry sums to zero.
2. A retried request never moves money twice.
3. Two parallel payments cannot spend the same balance.
4. A merchant outage does not lose webhooks.
5. Differences between the ledger and the bank are found and explained.

**Not in scope:** real money, real cards, real bank connections, the NACHA file format, UI, Kubernetes (added later through `chivito-cluster`).

## 3. Stack and decisions

| Area | Choice | Why |
|---|---|---|
| Core | Java 21, Spring Boot 4.2.x, Maven | Main stack. Boot 3.5 left open-source support in June 2026. If a dependency does not support 4.2 yet, use 4.1.x |
| Data access | `JdbcClient`, plain SQL | Locks and transactions stay visible |
| Database | PostgreSQL 17, Flyway (`spring-boot-starter-flyway`) | Schemas `core` and `webhooks` |
| Webhooks and bank simulator | Go (latest stable), `net/http`, `pgx` v5 | One well-bounded use of Go |
| Contract | OpenAPI in `api/openapi.yaml`, written first | |
| Tests | JUnit 5, Testcontainers, `go test -race` | Real PostgreSQL, no H2 |
| Local run | Docker Compose, Makefile | Work inside WSL2, not under `/mnt/c` |

Fixed rules:

- Amounts are `BIGINT` minor units plus a currency code. Never `double`. MVP currency: USD.
- Postings are append-only. A mistake is fixed with a reversing entry.
- Balances are calculated from postings. There is no balance column in the MVP.
- No HTTP call inside a database transaction.

## 4. Architecture

```mermaid
flowchart LR
  M[Merchant client] -->|REST + Idempotency-Key| C[core<br/>Java, Spring Boot]
  C --> DB[(PostgreSQL)]
  DB -->|outbox, read-only| W[webhook-dispatcher<br/>Go]
  W -->|signed POST| S[webhook-sink<br/>demo merchant]
  C -->|batch CSV| B[bank-sim<br/>Go CLI]
  B -->|results CSV + statement CSV| C
```

```
mate-ledger/
  PLAN.md  README.md  Makefile  docker-compose.yml
  api/openapi.yaml
  core/
    src/main/java/io/github/i1ich/mateledger/
      ledger/  payments/  idempotency/  outbox/  ach/  recon/
    src/main/resources/db/migration/
  go/
    go.mod
    cmd/webhook-dispatcher/  cmd/webhook-sink/  cmd/bank-sim/
    internal/
  docs/design.md  docs/runbook.md
  .github/workflows/ci.yml
```

Only `ledger` writes postings. Other packages call `ledger.post(entry)`.

## 5. Ledger model

| Account | Type | One per |
|---|---|---|
| `BANK_CASH` | Asset | Platform |
| `ACH_RECEIVABLE` | Asset | Platform |
| `CUSTOMER_PENDING` | Liability | Customer |
| `CUSTOMER_AVAILABLE` | Liability | Customer |
| `CUSTOMER_HELD` | Liability | Customer |
| `MERCHANT_PAYABLE` | Liability | Merchant |
| `PAYOUT_IN_TRANSIT` | Liability | Platform |
| `FEE_REVENUE` | Revenue | Platform |

Postings store a signed amount: debit is positive, credit is negative.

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

- **Zero sum:** a deferred constraint trigger rejects any entry whose postings do not sum to 0.
- **Append-only:** a trigger rejects `UPDATE` and `DELETE` on journal tables.
- **No double posting:** unique `(entry_type, reference)` on `journal_entry`.
- **No overspending:** before a debit, lock the payer's account row with `SELECT ... FOR UPDATE`, calculate the balance, then post. Lock several accounts in id order. Do not lock `BANK_CASH` or `FEE_REVENUE`: they would serialize every payment.
- **Known exception:** a deposit return can push a customer below zero if the money is already spent. Post it anyway and mark the customer `RESTRICTED`.

## 6. Payment states and API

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

One capture per payment. A partial capture releases the rest of the hold.

| Endpoint | Purpose |
|---|---|
| `POST /v1/customers`, `POST /v1/merchants` | Create a party and its accounts |
| `GET /v1/accounts/{id}/balance` | Balance calculated from postings |
| `POST /v1/deposits` | Wallet top-up by ACH debit |
| `POST /v1/payments` | Create |
| `POST /v1/payments/{id}/authorize`, `/capture`, `/void`, `/refund` | Move through the states |
| `GET /v1/payments/{id}` | Current state |
| `POST /v1/payouts` | Merchant withdrawal by ACH credit |
| `POST /v1/webhook-endpoints` | Register a URL, get a secret |
| `POST /v1/webhook-endpoints/{id}/rotate-secret` | Rotate the secret |
| `POST /internal/ach/batches?date=` | Build the batch file |
| `POST /internal/ach/results`, `/internal/statements` | Load bank files |
| `POST /internal/recon/runs?date=`, `GET /internal/recon/breaks` | Run and review reconciliation |
| `POST /internal/recon/breaks/{id}/resolve` | Close a break, reason required |

Auth: merchant API key (stored hashed) for `/v1`, a separate key for `/internal`. Errors use `application/problem+json`.

### Idempotency

Every `/v1` write requires `Idempotency-Key`. The key row, the business change and the stored response commit in **one transaction**.

| Case | Result |
|---|---|
| No key | 400 |
| New key | Process, store the response |
| Same key, same body | Return the stored response |
| Same key, different body | 422 `idempotency_key_reused` |
| Same key in parallel | The second request waits on the unique index, then gets the stored response |
| Server error | Rollback frees the key, so a retry is safe |

A decline for insufficient funds is a normal committed result, not an exception that rolls back.

## 7. Build plan (7 evenings, 2-3 hours each)

Commit after each numbered step.

### Evening 1: skeleton and ledger

1. Repo, Spring Boot project, Docker Compose with PostgreSQL, CI running `./mvnw verify`.
2. Migrations: `account`, `journal_entry`, `posting`, both triggers.
3. `ledger.post(entry)` and the balance query.

**Done when:** tests prove that an unbalanced entry, an update and a duplicate reference are all rejected by PostgreSQL.

### Evening 2: payments

4. `openapi.yaml` for customers, merchants and payments.
5. Payment state machine with ledger postings. Seed wallets in tests with a direct ledger entry.
6. Account locking.

**Done when:** 20 parallel authorizations of 10 against a balance of 100 give exactly 10 successes, and the final balance is 0.

### Evening 3: idempotency and outbox

7. Idempotency for all writes.
8. `outbox_event` row in the same transaction as each state change.

**Done when:** every row of the idempotency table above has a test, and 10 parallel requests with one key create one payment and one event.

**Milestone v0.1: tag it. The ledger and API are demoable.**

### Evening 4: Go dispatcher, delivery

9. Go module, `webhook-sink` that can fail on demand.
10. `webhook-dispatcher`: copy new outbox events into `webhooks.delivery` with an anti-join, not "id greater than last seen" (a late commit would be skipped).
11. Claim rows with `FOR UPDATE SKIP LOCKED` and a lease, commit, then send through a worker pool with timeouts.

**Done when:** a captured payment reaches the sink, and killing the dispatcher mid-run loses no events.

### Evening 5: Go dispatcher, reliability

12. Header `Mate-Signature: t=<unix>,v1=<hex>`: HMAC-SHA256 over `<t>.<body>`. During rotation send two `v1` values for 24 hours.
13. Exponential backoff with full jitter, 8 attempts, then `DEAD`. Endpoint to replay dead deliveries.
14. Safety: no redirects, block private IP addresses unless a dev flag is set.

**Done when:** sink down, then up: events arrive. Sink down for all attempts: the delivery is `DEAD`, and replay delivers it. `go test -race` is clean.

**Milestone v0.2.**

### Evening 6: ACH-like rail

15. Deposits, payouts and the batch CSV job in core.
16. `bank-sim` CLI: reads a batch, writes a results file and a statement file. Account ending `01` returns R01 (insufficient funds), `03` returns R03 (no account), `91` returns R01 after settlement. Business dates are arguments, so no waiting.
17. Load files idempotently: unique file hash and unique line id.

**Done when:** the normal, early-return and late-return cases end with correct balances, and loading a file twice changes nothing.

### Evening 7: reconciliation and release

18. Reconciliation: match statement lines to `BANK_CASH` postings by reference and amount. Breaks: `MISSING_IN_BANK`, `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH`, `DUPLICATE`. `bank-sim --inject <type>` creates each one.
19. Metrics: payments, failed webhooks, open breaks. Structured logs with a correlation id. `docs/runbook.md`.
20. README, `docs/design.md`, `make demo`.

**Done when:** each injected error produces exactly one break of the right type, and `make demo` runs everything from a clean clone.

**Milestone v1.0.**

## 8. If time is short

- **Minimum worth publishing:** v0.1 (evenings 1-3).
- **Cut first:** metrics, then the manual break workflow, then payouts.
- **Never cut:** the concurrency, idempotency and zero-sum tests.
- **After v1.0:** deploy to `chivito-cluster`, USD/UYU with FX quotes, a mock KYC gate, balance snapshots.

## 9. README checklist

- [x] First line: "A learning project: a simulated payments core. It does not process real money."
- [x] Architecture diagram, ledger table, payment state diagram
- [x] How to run, in 5 commands or fewer
- [x] Failure scenarios and the test that covers each: duplicate request, double spend, merchant down, late return, reconciliation break
- [x] "What I would change for production"
- [x] CI badge

## 10. Kickoff prompt for Claude Code

```
Read PLAN.md. Implement Evening 1 only, then stop.
Follow the decisions in sections 3 and 5 exactly. If one does not work, explain why and ask
before changing it. Write the test for each "Done when" first. Check the current stable
versions of dependencies instead of relying on memory. One commit per numbered step.
At the end, show me the test results and the three most important design decisions in the
code, so I can explain them myself.
```
