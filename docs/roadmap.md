# Roadmap: order of work and acceptance criteria

This file turns [PLAN.md](../PLAN.md) into an ordered checklist. `PLAN.md` holds the decisions;
this file says **in what order** to build, **what to write first**, and **how to know a step is done**.

Status legend: `[ ]` not started, `[~]` in progress, `[x]` done.

---

## 0. How every step is done

Each numbered step (1-20) follows the same loop:

1. **Test first.** Write the failing test for the step's acceptance criteria.
2. **Implement** the smallest thing that makes it pass.
3. **Verify locally:** `make test` (Java) and/or `make go-test` (Go) are green.
4. **Commit** with the message given in the step: one commit per step, Conventional Commits style.
5. **Tick** the checkboxes here in the same commit.

### Definition of Done (applies to every step)

- [ ] All tests pass locally and in CI.
- [ ] Tests hit real PostgreSQL 17 (Testcontainers), never H2 or mocks of the database.
- [ ] Money is `BIGINT` minor units + `CHAR(3)` currency. No `double`/`float`/`BigDecimal` for stored amounts.
- [ ] No HTTP call happens while a database transaction is open.
- [ ] No `UPDATE`/`DELETE` on `journal_entry` or `posting` anywhere in the code.
- [ ] Only the `ledger` package inserts postings.
- [ ] New SQL lives in a new Flyway migration; old migrations are never edited after they are committed.
- [ ] Any change to a decision in PLAN.md sections 3 or 5 is discussed first and recorded in `docs/design.md`.

### Testing traps to remember

- **Deferred triggers fire at COMMIT.** A test wrapped in Spring's `@Transactional` rolls back and
  never reaches the zero-sum check. Ledger invariant tests must commit for real
  (use `TransactionTemplate` or plain JDBC with `commit()`), then assert on the exception.
- **Concurrency tests need real parallelism:** a thread pool, a `CountDownLatch` start gate, and a
  Hikari pool at least as large as the thread count, otherwise the test only proves queueing.
- **Clean state between tests:** truncate non-journal tables or create fresh parties per test.
  Journal tables reject `DELETE`; give the test container a fresh schema per test class instead.

---

## Evening 0: environment (before step 1, ~30 min)

Not a numbered step; no commit except the scaffold already in the repo.

- [x] Move work into WSL2: `git clone` into `~/src/mate-ledger` in Ubuntu (PLAN.md §3: not under `/mnt/c`).
- [~] In WSL2: JDK 21, Go latest stable, `make`, `gh` installed. **Left:** enable Docker Desktop WSL integration for Ubuntu.
- [ ] `gh auth login`, then set the GitHub topics from PLAN.md §1 (description is already set).
- [x] `make db-up` starts PostgreSQL 17 and `make psql` connects. Host port is `MATE_DB_PORT` (default 5432)
      when another project already uses 5432.
- [x] Look up the current stable versions and write them into `docs/design.md` ("Versions" section):
      Spring Boot 4.2.x (fallback 4.1.x), Testcontainers, Flyway, Go, pgx v5.

**Accepted when:** `docker compose ps` shows `postgres` healthy, and the version list is filled in.

---

## Evening 1: skeleton and ledger

Goal: PostgreSQL itself refuses to lose or create money.

### Step 1. Spring Boot project, Compose, CI

- Generate `core/` with Spring Initializr: Maven, Java 21, Boot 4.2.x, group `io.github.i1ich`,
  artifact `mate-ledger-core`, package `io.github.i1ich.mateledger`.
  Dependencies: Web, JDBC, Flyway (`spring-boot-starter-flyway`), PostgreSQL driver, Validation,
  Actuator, Testcontainers (PostgreSQL), Spring Boot Testcontainers support.
- `application.yml` points at the Compose database; tests use `@ServiceConnection` with a
  `postgres:17` container.
- `.github/workflows/ci.yml`: checkout, setup JDK 21 with Maven cache, `./mvnw -B verify` in `core/`.

Tests first:
- [x] `ApplicationStartsTest`: context loads against a Testcontainers PostgreSQL 17.

Acceptance:
- [x] `cd core && ./mvnw verify` is green on a clean clone.
- [x] CI workflow is green on GitHub.
- [x] `mvnw` is executable and has LF line endings (checked by CI running it).

Commit: `chore(core): bootstrap Spring Boot project, compose and CI`

### Step 2. Ledger schema and triggers

Migration `V1__ledger.sql` (schema `core`):

| Table | Key columns |
|---|---|
| `account` | `id`, `code` (`BANK_CASH` ...), `type` (ASSET/LIABILITY/REVENUE), `owner_type`, `owner_id`, `currency`, `created_at`; unique `(code, owner_type, owner_id, currency)` |
| `journal_entry` | `id`, `entry_type`, `reference`, `created_at`; **unique `(entry_type, reference)`** |
| `posting` | `id`, `entry_id` FK, `account_id` FK, `amount BIGINT` (debit +, credit -), `currency`; `CHECK (amount <> 0)` |

Triggers:
- **Zero sum:** `CONSTRAINT TRIGGER ... AFTER INSERT ON posting DEFERRABLE INITIALLY DEFERRED FOR EACH ROW`
  checks `SUM(amount) = 0` for the row's `entry_id` (and per currency).
- **At least two postings:** deferred constraint trigger on `journal_entry` insert: an entry with
  fewer than 2 postings is rejected at commit (otherwise an empty entry passes the zero-sum check).
- **Append-only:** `BEFORE UPDATE OR DELETE` row trigger on `journal_entry` and `posting` raises;
  `BEFORE TRUNCATE` statement trigger on both raises.
- Posting currency must equal the account currency (check in the trigger or via a composite FK).

Tests first (`LedgerConstraintsTest`, real commits):
- [x] Unbalanced entry (+100 / -90) is rejected at commit; nothing is persisted.
- [x] Entry with a single posting is rejected.
- [x] `UPDATE posting SET amount = ...` is rejected.
- [x] `DELETE FROM posting` and `DELETE FROM journal_entry` are rejected.
- [x] Second entry with the same `(entry_type, reference)` is rejected.
- [x] Posting with amount 0 is rejected.
- [x] A balanced entry commits.

Also covered: `TRUNCATE` rejected, empty entry rejected, per-currency balance, currency must match the account.

Acceptance: all of the above pass against PostgreSQL, with the error raised **by the database**,
not by Java checks.

Commit: `feat(ledger): schema with zero-sum, append-only and unique-reference constraints`

### Step 3. `Ledger.post(entry)` and balance query

- `ledger` package: `Ledger.post(JournalEntry)`, `Ledger.balance(accountId)`.
- `JournalEntry` is a record: `entryType`, `reference`, list of `Posting(accountId, amount, currency)`.
  Java validates sum = 0 early for a nice error, but the database stays the source of truth.
- Balance = `SELECT COALESCE(SUM(amount), 0) FROM posting WHERE account_id = ?`.
  Liability balances are shown as `-SUM` (credit-normal); document the sign rule in `docs/design.md`.
- `post` on a duplicate `(entry_type, reference)` throws a typed `DuplicateEntryException`.

Tests first (`LedgerTest`):
- [x] Posting a balanced entry changes both account balances by the right signed amounts.
- [x] Balance of an account with no postings is 0.
- [x] Duplicate reference surfaces as `DuplicateEntryException`.
- [x] Sum of all postings in the database is 0 after any test (shared assertion helper, reused later).

Acceptance (Evening 1 "Done when"):
- [x] Unbalanced entry, update and duplicate reference are all rejected by PostgreSQL, proven by tests.
- [x] `./mvnw verify` green locally and in CI.

Commit: `feat(ledger): post entries and calculate balances from postings`

---

## Evening 2: payments

Goal: two parallel payments cannot spend the same balance.

### Step 4. OpenAPI contract

- `api/openapi.yaml` (OpenAPI 3.1): customers, merchants, account balance, payments and their
  transitions. Includes `Idempotency-Key` header parameter (required on writes), API key security
  scheme, and a `Problem` schema (`application/problem+json`, RFC 9457).
- Amounts in the API: `{ "amount": 1000, "currency": "USD" }` (integer minor units).

Acceptance:
- [x] The spec validates (e.g. `npx @redocly/cli lint api/openapi.yaml` or an equivalent in CI).
- [x] Every endpoint in PLAN.md §6 for customers, merchants and payments is present with
      request, response and error shapes.

Commit: `docs(api): OpenAPI contract for customers, merchants and payments`

### Step 5. Payment state machine with postings

- Migration: `customer`, `merchant` (with hashed API key), `payment` (`id`, `merchant_id`,
  `customer_id`, `amount`, `captured_amount`, `refunded_amount`, `currency`, `status`, timestamps).
- Creating a customer creates `CUSTOMER_PENDING/AVAILABLE/HELD`; a merchant gets `MERCHANT_PAYABLE`.
  Platform accounts are seeded by migration.
- Transitions exactly as in the PLAN.md §6 diagram; each one posts the entry from §5 with
  `reference = payment id` (refunds use the refund row id, see `docs/design.md`).
- Fee: fixed rule in config (e.g. 2% rounded half-up in minor units); document it.
- Partial capture releases the rest of the hold in the **same** transaction.
- Insufficient funds -> status `DECLINED`, committed, HTTP 200/201 with the payment body (not a 5xx).
- Illegal transition -> 409 problem `invalid_state_transition`.
- Test seed: a direct ledger entry `BANK_CASH` debit / `CUSTOMER_AVAILABLE` credit.

Tests first:
- [x] Every allowed transition and its postings (authorize, void, full capture, partial capture,
      partial refund, full refund).
- [x] Every forbidden transition returns 409 and posts nothing.
- [x] Authorize above available balance -> `DECLINED`, no postings.
- [x] Refund total can never exceed captured amount.
- [x] Global zero-sum assertion holds after each test.

Commit: `feat(payments): payment state machine backed by ledger postings`

### Step 6. Account locking

- Before any debit of a customer or merchant account: `SELECT ... FROM account WHERE id = ANY(?) ORDER BY id FOR UPDATE`,
  then compute the balance, then post, all in one transaction.
- Never lock `BANK_CASH` or `FEE_REVENUE`.
- Lock order is always ascending id (no deadlocks).

Tests first (`ConcurrentAuthorizationTest`):
- [x] Balance 100, 20 threads authorize 10 each at the same instant -> exactly 10 `AUTHORIZED`,
      10 `DECLINED`, available balance 0, held balance 100.
- [x] Run it 5 times in a loop in the test (flakiness check).
- [x] Opposite-order multi-account operations finish without deadlock.

Also covered: parallel captures of one payment capture once; parallel refunds never exceed the
captured amount (payment row lock).

Acceptance (Evening 2 "Done when"): the 20x10-against-100 test is green and stable.

Commit: `feat(ledger): lock payer accounts in id order before debits`

---

## Evening 3: idempotency and outbox

Goal: a retried request never moves money twice; every state change has exactly one event.

### Step 7. Idempotency for all `/v1` writes

- Table `idempotency_key`: `(merchant_id, key)` primary/unique, `request_hash` (SHA-256 of method +
  path + canonical body), `response_status`, `response_body jsonb`, `created_at`.
- Flow in **one** transaction: `INSERT ... ON CONFLICT DO NOTHING` -> if inserted: run business
  logic, store response, commit. If not inserted: the insert waited on the unique index for the
  other transaction; read the stored row and compare hashes.
- Implemented once (filter/interceptor + service), not per endpoint.
- Keys expire after 24 h (cleanup job; documented, not required for v0.1).

Tests first, one per row of the PLAN.md §6 idempotency table:
- [x] No key -> 400 problem.
- [x] New key -> processed, response stored.
- [x] Same key, same body -> identical stored response, no new postings.
- [x] Same key, different body -> 422 `idempotency_key_reused`.
- [x] Same key in parallel -> one processing, all callers get the same response.
- [x] Server error (injected exception) -> rollback, key is free, retry succeeds.
- [x] A `DECLINED` result is stored and replayed (it is a committed result).

Commit: `feat(idempotency): idempotency keys for all v1 writes`

### Step 8. Transactional outbox

- Table `outbox_event`: `id uuid`, `aggregate_type`, `aggregate_id`, `event_type`
  (`payment.authorized`, `payment.captured`, ...), `payload jsonb`, `created_at`.
- Written in the same transaction as the state change, through one `Outbox.publish(...)` method.
- No sending from core: the Go dispatcher reads this table.

Tests first:
- [x] Each state transition writes exactly one event with the right type and payload.
- [x] A rolled-back transition writes no event.
- [x] 10 parallel requests with one idempotency key -> 1 payment, 1 `payment.created` event.

Acceptance (Evening 3 "Done when"): every idempotency row has a test; the 10-parallel test is green.

Commit: `feat(outbox): write outbox events in the same transaction as state changes`

### Milestone v0.1

- [x] README first draft: disclaimer line, how to run, ledger table, state diagram.
- [x] CI green on `main`.
- [x] `git tag -a v0.1 -m "Ledger, payments, idempotency, outbox"` and push the tag.

---

## Evening 4: Go dispatcher, delivery

Goal: a merchant outage does not lose webhooks (part 1: at-least-once delivery).

### Step 9. Go module and webhook-sink

- `go/go.mod` module `github.com/i1ich/mate-ledger/go`.
- `cmd/webhook-sink`: HTTP server that logs received events and verifies signatures (once step 12
  exists). Failure modes controlled by flags or an admin endpoint: `--fail-rate`, `--down`,
  `--slow=5s`, status code to return.
- Add to `docker-compose.yml`.

Tests first:
- [x] Sink returns configured failure codes; `go test -race ./...` green.

Commit: `feat(go): webhook-sink with on-demand failures`

### Step 10. Fan-out outbox -> deliveries (anti-join)

- Migration (owned by core's Flyway): schema `webhooks`, table `webhooks.delivery`
  (`id`, `event_id`, `endpoint_id`, `status` PENDING/IN_FLIGHT/DELIVERED/DEAD, `attempts`,
  `next_attempt_at`, `lease_until`, `last_error`), unique `(event_id, endpoint_id)`.
  `core.webhook_endpoint` (`id`, `merchant_id`, `url`, `secret`, `previous_secret`,
  `previous_secret_expires_at`).
- DB role for the dispatcher: `SELECT` on `core.outbox_event` and `core.webhook_endpoint`,
  read/write on `webhooks.*` only.
- Fan-out query: `INSERT INTO webhooks.delivery ... SELECT ... FROM core.outbox_event e JOIN core.webhook_endpoint w ON ... WHERE NOT EXISTS (SELECT 1 FROM webhooks.delivery d WHERE d.event_id = e.id AND d.endpoint_id = w.id) ON CONFLICT DO NOTHING`,
  limited to a recent window (e.g. last 7 days) so the scan stays bounded.

Tests first:
- [x] Event committed late (lower id/created_at than an already-copied one) is still copied.
- [x] Running fan-out twice creates no duplicates.

Commit: `feat(dispatcher): copy outbox events to deliveries with an anti-join`

### Step 11. Claim, lease, send

- Claim: `UPDATE ... SET status='IN_FLIGHT', lease_until=now()+30s WHERE id IN (SELECT id ... WHERE status='PENDING' AND next_attempt_at <= now() OR (status='IN_FLIGHT' AND lease_until < now()) ORDER BY next_attempt_at LIMIT n FOR UPDATE SKIP LOCKED) RETURNING ...`,
  then **commit**, then send.
- Worker pool (bounded goroutines), `http.Client` with timeout, context cancellation on shutdown.
- Result written in a new short transaction.

Tests first:
- [x] Two dispatcher instances never send the same delivery at the same time.
- [x] A delivery whose lease expired (dispatcher killed) is picked up again.
- [x] End-to-end: capture a payment via core API -> sink receives `payment.captured`.

Acceptance (Evening 4 "Done when"): captured payment reaches the sink; killing the dispatcher
mid-run (test kills the process/context) loses no events.

Commit: `feat(dispatcher): claim deliveries with SKIP LOCKED and a lease`

---

## Evening 5: Go dispatcher, reliability

### Step 12. Signatures and secret rotation

- Header `Mate-Signature: t=<unix>,v1=<hex>`; HMAC-SHA256 over `<t>.<raw body>`.
- During 24 h after rotation, two `v1=` values (new and previous secret).
- Core endpoints: `POST /v1/webhook-endpoints` (returns secret once), `/rotate-secret`.
- Sink verifies with constant-time compare and a 5-minute timestamp tolerance.

Tests first:
- [x] Known-answer test (fixed secret, timestamp, body -> fixed hex).
- [x] During rotation both secrets verify; after 24 h only the new one is sent.
- [x] Tampered body or old timestamp fails verification.

Commit: `feat(dispatcher): HMAC signatures with secret rotation`

### Step 13. Backoff, DEAD, replay

- Full jitter: `delay = rand(0, min(cap, base * 2^attempt))`, base 1 s, cap 1 h (configurable,
  tests use milliseconds). 8 attempts, then `DEAD`.
- 2xx = delivered; 4xx/5xx/timeout = retry (document any exception, e.g. 410 -> disable endpoint).
- Replay: `POST /internal/webhooks/deliveries/{id}/replay` (or a dispatcher CLI command) resets a
  `DEAD` delivery to `PENDING` with attempts = 0.

Tests first:
- [x] Backoff values stay within bounds (property test with fixed seed).
- [x] Sink down then up -> delivered.
- [x] Sink down for all attempts -> `DEAD`; replay -> delivered.

Commit: `feat(dispatcher): exponential backoff with full jitter, dead letters and replay`

### Step 14. Outbound safety

- `CheckRedirect` returns an error (no redirects).
- Block private, loopback, link-local and metadata addresses (`10/8`, `172.16/12`, `192.168/16`,
  `127/8`, `169.254/16`, `::1`, `fc00::/7`, `fe80::/10`) **at dial time** via `net.Dialer.Control`,
  so DNS rebinding cannot bypass the check. Flag `--allow-private` for local dev / Compose.
- Response body read is size-limited.

Tests first:
- [x] Redirect response is a failed attempt, not followed.
- [x] URL resolving to 127.0.0.1 is refused without the flag, allowed with it.

Acceptance (Evening 5 "Done when"): down-then-up delivers; all-attempts-down is `DEAD` and replay
delivers; `go test -race ./...` clean.

Commit: `feat(dispatcher): block redirects and private addresses`

### Milestone v0.2

- [x] README: webhook section, signature verification example.
- [x] `git tag -a v0.2` and push.

---

## Evening 6: ACH-like rail

Goal: deposits and payouts move through pending states; returns are handled.

### Step 15. Deposits, payouts, batch CSV

- `POST /v1/deposits` posts "deposit submitted"; `POST /v1/payouts` posts "payout submitted"
  (with locking of `MERCHANT_PAYABLE`; insufficient balance -> rejected, committed).
- `POST /internal/ach/batches?date=YYYY-MM-DD` writes one CSV of all un-batched items:
  `line_id, type (DEBIT|CREDIT), reference, account_number, amount, currency`.
- Each item is batched exactly once (`batch_id` set in the same transaction).

Tests first:
- [x] Deposit and payout postings match PLAN.md §5.
- [x] Building the batch twice for the same date does not include an item twice.

Commit: `feat(ach): deposits, payouts and batch file generation`

### Step 16. `bank-sim` CLI

- `bank-sim settle --batch in.csv --date 2026-01-05 --out results.csv --statement statement.csv`.
- Rules by account number suffix: `01` -> R01 before settlement; `03` -> R03 before settlement;
  `91` -> settles, then R01 return on a later date (`--return-date`). Others settle.
- Statement lines: `line_id, date, reference, amount (signed), description`.
- Deterministic output for the same input (golden-file tests).

Tests first:
- [x] Golden files for normal, `01`, `03`, `91` cases.

Commit: `feat(bank-sim): settle batches and produce results and statements`

### Step 17. Idempotent file loading

- `POST /internal/ach/results` and `/internal/statements` accept a CSV.
- `bank_file` table with unique `sha256`; each line has a unique `(file_kind, line_id)`.
- Results apply the §5 entries: settled, returned before settlement, returned after settlement.
  Late deposit return can make a customer negative: post it, set customer `RESTRICTED`.

Tests first:
- [x] Normal deposit -> customer available 100, `BANK_CASH` 100.
- [x] Early return -> customer 0, no cash.
- [x] Late return after spending -> customer negative, status `RESTRICTED`, zero-sum holds.
- [x] Payout settled / returned early / returned late.
- [x] Same file loaded twice -> no change; same line in a different file -> ignored.

Acceptance (Evening 6 "Done when"): the three deposit cases end with correct balances; double load
changes nothing.

Commit: `feat(ach): load bank results and statements idempotently`

---

## Evening 7: reconciliation and release

### Step 18. Reconciliation

- `POST /internal/recon/runs?date=` matches statement lines to `BANK_CASH` postings by
  `reference` and `amount` for the business date.
- Break types: `MISSING_IN_BANK`, `MISSING_IN_LEDGER`, `AMOUNT_MISMATCH`, `DUPLICATE`.
- Re-running for the same date does not duplicate breaks (unique per run key / line).
- `GET /internal/recon/breaks`, `POST /internal/recon/breaks/{id}/resolve` (reason required).
- `bank-sim --inject <type>` produces each break type in the statement.

Tests first:
- [x] Clean day -> 0 breaks.
- [x] Each `--inject` type -> exactly one break of that type.
- [x] Resolve without a reason -> 400.

Commit: `feat(recon): reconcile bank statement against BANK_CASH postings`

### Step 19. Observability

- Micrometer metrics: `payments_total{status}`, `webhook_deliveries_failed_total`,
  `webhook_deliveries_dead`, `recon_breaks_open`. Go side exposes Prometheus metrics too.
- JSON logs with a correlation id (`X-Correlation-Id` in, MDC, echoed out; carried into outbox
  payload and webhook headers).
- `docs/runbook.md`: dead webhooks, open breaks, restricted customers, stuck leases.

Acceptance:
- [x] `/actuator/prometheus` shows the metrics; a request's correlation id appears in core logs and
      dispatcher logs. (`webhook_deliveries_failed_total` is on the dispatcher's `/metrics`, see
  `docs/design.md`.)

Commit: `feat(ops): metrics, correlation ids and runbook`

### Step 20. Docs and `make demo`

- `make demo`: Compose up, create customer + merchant + webhook endpoint, deposit, run bank-sim,
  load files, pay, capture, payout, reconcile, print balances and breaks.
- README completed per PLAN.md §9; `docs/design.md` explains the main decisions.

Acceptance (Evening 7 "Done when"):
- [x] Each injected error produces exactly one break of the right type.
- [~] `make demo` works from a fresh `git clone` in WSL2 with only Docker, JDK 21, Go, make installed.
      Checked from a fresh clone in a Linux container (Docker, Go, make). **Left:** run it in WSL2 itself
      (needs Docker Desktop WSL integration, see Evening 0).

Commit: `docs: README, design notes and make demo`

### Milestone v1.0

- [x] All README checklist items in PLAN.md §9 ticked.
- [x] `git tag -a v1.0` and push.

---

## Traceability: the five proofs and their tests

| Proof (PLAN.md §2) | Test(s) | Step |
|---|---|---|
| Money is never created or lost | `LedgerConstraintsTest`, global zero-sum assertion | 2, 3 |
| A retried request never moves money twice | `IdempotencyTest` (all 6 rows), 10-parallel-one-key | 7, 8 |
| Parallel payments cannot spend the same balance | `ConcurrentAuthorizationTest` | 6 |
| A merchant outage does not lose webhooks | dispatcher kill test, down/up, DEAD + replay | 11, 13 |
| Ledger vs bank differences are found | recon tests with `--inject` per type | 18 |

## Order and dependencies

```mermaid
flowchart LR
  S1[1 bootstrap] --> S2[2 schema] --> S3[3 ledger.post]
  S3 --> S4[4 OpenAPI] --> S5[5 payments] --> S6[6 locking]
  S6 --> S7[7 idempotency] --> S8[8 outbox] --> V01{{v0.1}}
  V01 --> S9[9 sink] --> S10[10 fan-out] --> S11[11 claim/send]
  S11 --> S12[12 signatures] --> S13[13 retries] --> S14[14 safety] --> V02{{v0.2}}
  S8 --> S15[15 deposits/payouts]
  S15 --> S16[16 bank-sim] --> S17[17 file load] --> S18[18 recon]
  V02 --> S19[19 observability]
  S18 --> S19 --> S20[20 docs + demo] --> V1{{v1.0}}
```

Evenings 6-7 (ACH, recon) depend only on v0.1, not on the Go dispatcher; if Go work stalls,
they can go first.

## Risks and decision points

| Risk | What to do |
|---|---|
| A dependency does not support Spring Boot 4.2 yet | Use 4.1.x (allowed by PLAN.md §3); note it in `docs/design.md` |
| Deferred-trigger tests pass vacuously because the test rolled back | Tests commit for real; also assert the row is absent afterwards |
| Concurrency test flaky | Start gate latch, enough DB connections, repeat 5x in the test |
| Anti-join scan gets slow as outbox grows | Bounded time window + index on `outbox_event(created_at)` |
| Repo lives under `C:\` / `/mnt/c` | Slow Docker bind mounts and CRLF problems: clone into WSL2 home |
| CRLF breaks `mvnw` or shell scripts | `.gitattributes` forces LF (already in the repo) |

## Time budget

| Evening | Steps | Milestone |
|---|---|---|
| 0 | environment | |
| 1 | 1-3 | |
| 2 | 4-6 | |
| 3 | 7-8 | **v0.1** (minimum worth publishing) |
| 4 | 9-11 | |
| 5 | 12-14 | **v0.2** |
| 6 | 15-17 | |
| 7 | 18-20 | **v1.0** |

If an evening runs over, follow PLAN.md §8: cut metrics, then the manual break workflow, then
payouts. Never cut the concurrency, idempotency and zero-sum tests.
