# Design notes

Decisions are fixed in [PLAN.md](../PLAN.md) sections 3 and 5. This file records **why**, the
details chosen during implementation, and any deviation (each deviation needs a dated entry).

## Versions

Checked on 2026-12-09 against start.spring.io, Maven Central, go.dev and the Go module proxy.
Java-side library versions are managed by the Spring Boot BOM; do not pin them separately.

| Component | Version | Source |
|---|---|---|
| Java | 21 (Temurin in CI, OpenJDK 21.0.13 in WSL2) | PLAN.md |
| Spring Boot | 4.2.0 (current GA) | start.spring.io |
| Maven | 3.10.2 (wrapper 3.3.4) | Initializr |
| PostgreSQL | 17 (`postgres:17`, 17.12 at time of check) | PLAN.md |
| Flyway | 12.11.0 | Boot BOM |
| Testcontainers | 2.0.5 | Boot BOM |
| PostgreSQL JDBC | 42.7.14 | Boot BOM |
| Go | 1.27.5 | go.dev |
| pgx | v5.13.0 | proxy.golang.org |
| testcontainers-go | v0.45.0 (checked 2026-12-14) | proxy.golang.org |
| google/uuid | v1.6.0 (checked 2026-12-14) | proxy.golang.org |
| prometheus/client_golang | v1.25.0 (checked 2026-12-14) | proxy.golang.org |
| micrometer-registry-prometheus | managed by the Boot BOM | Boot BOM |
| GitHub Actions | checkout v7, setup-java v6, setup-go v7 | GitHub releases |

## Ledger

**Storage.** `core.account`, `core.journal_entry`, `core.posting` (migration `V1__ledger.sql`).
Postings store a signed `BIGINT`: debit positive, credit negative.

**Rules enforced by PostgreSQL**, each with a named constraint so errors are easy to tell apart:

| Rule | How | Constraint name |
|---|---|---|
| Entry sums to zero per currency | deferred constraint trigger on `posting`, runs at COMMIT | `journal_entry_zero_sum` |
| Entry has at least two postings | deferred constraint trigger on `journal_entry` (an entry with no postings would never fire the posting trigger) | `journal_entry_min_two_postings` |
| Journal is append-only | `BEFORE UPDATE OR DELETE` row triggers and `BEFORE TRUNCATE` statement triggers | `journal_append_only` |
| One entry per business event | unique `(entry_type, reference)` | `journal_entry_type_reference_key` |
| No zero postings | `CHECK (amount <> 0)` | `posting_amount_not_zero` |
| Posting currency = account currency | composite FK `(account_id, currency)` -> `account (id, currency)` | `posting_account_currency_fkey` |
| Account type and owner follow from its code | `CHECK` constraints on `account` | `account_type_matches_code`, `account_owner_matches_code` |

Why deferred: postings of one entry are inserted one by one, so the sum is only meaningful when
the transaction ends. Consequence for tests: they must commit for real; a rolled-back test never
runs the check.

**Java side.** `Ledger.post(JournalEntry)` is the only code that inserts postings. It joins the
caller's transaction. `JournalEntry` checks balance in its constructor for a clear early error; the
database check stays the source of truth. `Posting.debit/credit` take a positive amount and set the
sign, so callers never write minus signs by hand.

**Balance sign.** `Ledger.balance` returns the balance in the account's natural direction: assets
`SUM(amount)`, liabilities and revenue `-SUM(amount)`. A customer wallet with 100 shows 100; a wallet
pushed below zero by a late ACH return shows a negative number.

**Known limitation.** A new, balanced pair of postings can still be attached to an entry committed
earlier: it keeps the sum at zero, but changes that entry. Code never does this (only `Ledger.post`
writes postings, always to the entry it just created). A database guard would check that the entry
row was inserted by the current transaction; left out for now because `xmin`-based checks break
with savepoints.

## Parties and auth

- **Merchant sign-up** (`POST /v1/merchants`) needs no key: it is how a demo merchant gets one.
  The key (`mk_test_` + 256 random bits) is returned once and stored as SHA-256. A fast hash is
  fine because the key is random, not a human password; lookup is by hash, so no timing leak.
- **A customer belongs to the merchant that created it** (`customer.merchant_id`). Only that
  merchant can charge it; a composite FK `payment (customer_id, merchant_id)` enforces it in the
  database. PLAN.md does not say who owns customers; this is the simplest rule that stops one
  merchant from charging another merchant's wallet.
- Anything owned by another merchant answers 404, not 403, so ids cannot be probed.

## Payments

- State machine in `PaymentStatus`, exactly the PLAN.md diagram, plus one self-loop:
  `PARTIALLY_REFUNDED -> PARTIALLY_REFUNDED` for a second partial refund.
- Journal entry types and references:

  | Transition | Entry type | Reference |
  |---|---|---|
  | authorize | `PAYMENT_AUTHORIZED` | payment id |
  | void | `PAYMENT_VOIDED` | payment id |
  | capture | `PAYMENT_CAPTURED` | payment id |
  | rest of hold after partial capture | `PAYMENT_HOLD_RELEASED` | payment id |
  | refund | `PAYMENT_REFUNDED` | refund id (`core.payment_refund`) |

  Unique `(entry_type, reference)` therefore allows one capture per payment and makes each refund
  post exactly once.
- **Fee:** `mate.fees.capture-bps` (200 = 2%) of the captured amount, rounded half-up in integer
  arithmetic. No fee posting when the fee rounds to 0 (postings cannot be 0).
- **Declines are results, not errors.** Insufficient funds or a `RESTRICTED` customer sets
  `DECLINED` with a `decline_code`, commits, and returns 200.
- **Refunds need merchant funds.** The merchant returns the full refunded amount while the
  platform keeps the fee (PLAN.md section 5), and MERCHANT_PAYABLE must not go below zero (the
  overspending rule, with the merchant as payer). So a full refund of a payment needs the fee
  from the merchant's other income; otherwise 409 `insufficient_merchant_balance`.
- Errors are RFC 9457 problems with a stable `code`; see `api/openapi.yaml`.

## Concurrency

**Problem.** Two authorizations of 10 against a wallet of 15 both read "15 available", both
post, and the wallet ends at -5. `ConcurrentAuthorizationTest` showed exactly this before locking
existed: 15 of 20 authorizations of 10 against 100 succeeded.

**Fix: lock, then read, then post, in one transaction.**

1. Lock the payment row (`SELECT ... FOR UPDATE`). Two transitions of one payment, such as two
   parallel captures, now run one after the other; the second sees the new status and gets 409.
2. Lock the accounts that will be debited: `Ledger.lockAccounts(...)` runs
   `SELECT ... WHERE id = ANY(?) ORDER BY id FOR NO KEY UPDATE`.
3. Read the balance, decide (authorize or decline), post, commit. Commit releases the locks.

**Why it works under READ COMMITTED.** Each statement takes a fresh snapshot. A transaction that
waited for the account lock reads the balance with a new statement after the lock is granted,
so it sees the postings the previous holder committed.

**Which accounts are locked.**

| Transition | Locked (besides the payment row) |
|---|---|
| authorize | `CUSTOMER_AVAILABLE` |
| capture, void | `CUSTOMER_HELD` |
| refund | `MERCHANT_PAYABLE` |

Platform accounts (`BANK_CASH`, `FEE_REVENUE`, ...) are never locked; `lockAccounts` refuses them.
Every payment credits them, so a lock there would serialize the whole platform. Credits take no
lock of ours: they cannot overspend.

**Why `FOR NO KEY UPDATE`.** Inserting a posting makes PostgreSQL take a key-share lock on its account,
to check the foreign key. `FOR UPDATE` blocks that, so a credit would wait for whoever is debiting the
account: authorize holds `AVAILABLE` and credits `HELD`, void holds `HELD` and credits `AVAILABLE`, and
the two deadlock. `FOR NO KEY UPDATE` still excludes every other debit but lets credits through.
`ConcurrentAuthorizationTest.differentTransitionsOfOneCustomerDoNotDeadlock` covers it.

**No deadlocks.** One global order: payment row first, then accounts in ascending id. Two
transactions that need the same rows ask for them in the same order, so neither can hold what the
other is waiting for. `AccountLockingTest.oppositeOrderTransfersDoNotDeadlock` covers it; with
locks taken in the caller's order instead, PostgreSQL reports `deadlock detected` within seconds.

**Tests.** 20 HTTP requests start together behind a latch; the Hikari pool (30 in tests) is
larger than the thread count, so the test exercises row locks, not connection queueing. The 20x10
against 100 scenario runs 5 rounds per test run.

## Idempotency

Implemented once for every `POST /v1/**`, in `IdempotencyFilter` (package `idempotency`), not per
endpoint. Table `core.idempotency_key`, primary key `(merchant_id, key)`.

**Flow.** The filter authenticates the key itself, then opens **one transaction** around the whole
request (the services' `@Transactional` methods join it):

1. `INSERT ... ON CONFLICT DO NOTHING` claims the key.
2. Claimed: the controller runs, the 2xx response is stored in the key row, commit. The response
   bytes are sent only after the commit succeeded.
3. Not claimed: this insert waited on the unique index while another request held the key.
   After that request committed, read the stored row: same request hash gives the stored response
   (header `Idempotent-Replayed: true`), a different hash gives 422 `idempotency_key_reused`.
   If the other request rolled back, the insert simply succeeds and this request proceeds.

**Request hash** = SHA-256 of `method \n path \n canonical body`. The body is re-serialized with
sorted keys and no whitespace, so reordered fields or pretty-printing on a retry still match.

**What is stored.** Only 2xx responses. A decline for insufficient funds is a 200 and is stored and
replayed. Any 4xx or 5xx rolls everything back including the key row, so the client can retry with
the same key (for a 4xx, after fixing the request). Consequence: a replayed key never returns an
old error, only an old success.

Failed attempts leave no trace for now; monitoring for them is in [TODO.md](../TODO.md).

**Order of checks.** 401 (API key) comes before 400 (`missing_idempotency_key`), because the key
is scoped to the merchant. The header must be 1-255 characters.

**`POST /v1/merchants` is the exception.** The header is required, but the response is not stored
or replayed: there is no merchant to scope the key to yet, and replaying would mean keeping the
plaintext API key in the database, which contradicts "stored only as a hash". A retried sign-up
creates a second merchant. No money moves in sign-up, so the "never moves money twice" guarantee
is unaffected.

**Expiry.** Keys are meant to live 24 h. The cleanup job is not built in v0.1; it would be
`DELETE FROM core.idempotency_key WHERE created_at < now() - interval '24 hours'` (index on
`created_at` exists). Until then a key is valid forever.

**Limits.** Request bodies over 1 MiB are rejected with 413 on idempotent paths.

## Outbox

Table `core.outbox_event` (`id`, `aggregate_type`, `aggregate_id`, `event_type`, `payload jsonb`,
`created_at`). `Outbox.publish(...)` is the only writer and is `Propagation.MANDATORY`: called
without an open transaction it fails, so an event can never be written for a change that is not
in the same transaction. `PaymentService` calls it last in every transition, so a rollback (for
example a commit-time failure) removes the event together with the postings and the new status.
Nothing is sent from core; the Go dispatcher reads the table.

| Transition | `event_type` | Extra payload |
|---|---|---|
| create | `payment.created` | |
| authorize | `payment.authorized` | |
| authorize, insufficient funds | `payment.declined` | `payment.decline_code` |
| capture | `payment.captured` | |
| void | `payment.voided` | |
| refund (partial or full) | `payment.refunded` | `refund.id`, `refund.amount`; `payment.status` tells partial from full |

Payload: `{"payment": {<same JSON as the API response>}}`, so a webhook consumer gets a snapshot
of the payment right after the change. `aggregate_id` is text so later aggregates (deposits,
payouts) need not be UUIDs. Rejected requests (409, 422, 404) change nothing and write no event.
`created_at` is indexed because the dispatcher scans a recent window (step 10).

## Webhooks

Core's Flyway owns every table, including schema `webhooks` (`V5__webhooks.sql`); the Go side only
reads and writes rows. The dispatcher logs in as a member of the group role `webhook_dispatcher`:
`SELECT` on `core.outbox_event` and `core.webhook_endpoint`, read/write on `webhooks.delivery`,
nothing else. The migration creates no login user, so no password is committed with the schema.

**Routing.** `outbox_event.merchant_id` (added in V5) says whose event it is, so the fan-out joins
on a column and not on a field inside the payload. An endpoint receives only events created after
it was registered.

**Fan-out** is an anti-join: "recent events that have no delivery for this endpoint". A cursor such
as "id or `created_at` greater than the last one seen" would skip a transaction that started
earlier and committed later. The scan is bounded to the last 7 days, which also means an event left
uncopied for longer than that is never delivered. The unique `(event_id, endpoint_id)` makes
parallel fan-outs harmless.

**Claim, commit, send, record.** A claim marks rows `IN_FLIGHT` with `lease_until`, in one
statement with `FOR UPDATE SKIP LOCKED`, and commits before any HTTP request. The outcome is
written by a second short statement.

- **No double send at the same time.** A send's deadline is counted from before the claim, and the
  send timeout (10 s) must be shorter than the lease (30 s), so a request is over before anyone else
  may claim the row. A dispatcher claims only as many rows as it has idle workers, so nothing waits
  in a queue while its lease runs out.
- **Fencing.** `attempts` grows at claim time and identifies the claim. A result from an owner whose
  lease was taken over changes nothing. An attempt cut off by a crash is therefore counted too.
- **At least once, not exactly once.** A dispatcher that dies after sending and before recording
  sends again. The body carries the event `id` (also in header `Mate-Event-Id`); consumers
  deduplicate by it. No ordering is promised.
- **Crash and shutdown.** A killed dispatcher's rows are picked up when their lease ends. On
  `SIGTERM` it claims nothing more and finishes the sends in progress.
- **Failures.** Anything but a 2xx is a failed attempt (see Retries below).

**Body.** `{"id": "<event id>", "type": "payment.captured", "created_at": "...", "data": <outbox payload>}`.
`data` also holds the `correlation_id` of the request behind the event (see Observability).

**Retries.** After failed attempt *n* the delivery waits a random time in
`[0, min(cap, base * 2^n)]` (full jitter; base 1 s, cap 1 h), and after 8 attempts it is `DEAD`.
Jitter matters because everything that failed during one outage would otherwise come back at the
same instant. With these defaults the waits are at most 2, 4, ... 128 s: an endpoint that is down
for more than about four minutes (two on average) ends up with dead letters, and the 1 h cap is
never reached. Raise `--max-attempts` or `--retry-base` to ride out longer outages.

Every non-2xx answer and every timeout is retried, with no exception. In particular `410 Gone` does
not disable the endpoint: the dispatcher may not write to `core`.

A dispatcher that dies during the last attempt leaves a row that may not be claimed again; the
others turn it `DEAD` once its lease is over.

**Replay** is a command, not an HTTP endpoint: `webhook-dispatcher replay <delivery id>` (in Compose,
`docker compose run --rm webhook-dispatcher replay <id>`) puts a `DEAD` delivery back to `PENDING`
with 0 attempts. It needs only the dispatcher's database role, so the dispatcher stays without a
listening port for commands and without credentials of its own to guard (its only listener is the
optional metrics one).

**Signatures.** `Mate-Signature: t=<unix>,v1=<hex>`, HMAC-SHA256 over `<t>.<raw body>`, keyed with
the secret string exactly as issued (`whsec_` included). The request is signed when it is sent, so
every retry has a fresh timestamp and a receiver can refuse anything older than 5 minutes.

**Secrets and rotation.** Secrets are stored in plain text, because signing needs the secret itself.
`rotate-secret` moves the current one to `previous_secret` for 24 hours, and meanwhile requests carry
two `v1` values, so the merchant can switch at any moment of that day. Only two secrets are kept:
rotating twice within a day drops the oldest at once, which is what one wants after a leak.

The two endpoint writes go through the idempotency filter like every `/v1` write, so their response,
secret included, is stored in `core.idempotency_key` and a retry with the same key returns the same
secret. That is the same database that already holds the secret, and the dispatcher role cannot read
that table. It differs from merchant sign-up, where the API key is otherwise stored only as a hash.

**Outbound safety.** Merchants choose the URLs, so without limits a webhook is a way to make the
dispatcher call things inside its own network (SSRF).

- **No redirects.** A 3xx is a failed attempt.
- **Public addresses only,** checked in `net.Dialer.Control`: after DNS resolution, on the address
  about to be connected to, so DNS rebinding cannot get around it. Refused: private (`10/8`,
  `172.16/12`, `192.168/16`, `fc00::/7`), loopback, link-local (which holds cloud metadata),
  multicast and unspecified, also in IPv4-mapped form. Beyond the roadmap's list: `100.64/10`,
  `0/8`, `198.18/15`, `240/4`, and the NAT64, 6to4 and IPv4-compatible ranges that can carry a
  private IPv4 address inside an IPv6 one.
- **No proxy.** `HTTP_PROXY` is ignored: behind a proxy the dialer would check the proxy's address.
- **Bounded response:** 64 KiB of headers and 64 KiB of body; the send timeout covers the rest.
- `--allow-private` turns the address check off. Compose sets it, because the demo sink is private.

Core accepts any well-formed http(s) URL: only the address actually dialled matters, and only the
dispatcher sees it. Plain `http` is allowed for the demo; production would require `https`.

**Tests.** Go tests run PostgreSQL 17 with core's migration files applied as they are, and connect
with the dispatcher's own role. The crash test kills a real dispatcher process mid-request.
`make e2e` captures a payment in the Compose stack and waits for it at the sink.

## ACH rail

**Deposits and payouts** (`V6__ach.sql`). The item id is the journal reference of every entry it
causes, so each step of an item can be posted only once.

| Step | Entry type |
|---|---|
| `POST /v1/deposits` | `DEPOSIT_SUBMITTED` |
| `POST /v1/payouts` | `PAYOUT_SUBMITTED` |

- A payout locks `MERCHANT_PAYABLE` before reading the balance. One the balance does not cover is
  stored as `REJECTED` (`insufficient_funds`) and returned with 201, like a declined payment.
- A `RESTRICTED` customer may still deposit: it is how a negative wallet gets paid back.
- Events: `deposit.submitted`, `payout.submitted`, `payout.rejected`.
- Account numbers are stored whole (the batch file needs them); responses and events carry only
  the last 4 digits.

**Batch file.** `POST /internal/ach/batches?date=` assigns every un-batched item to a new batch and
returns the CSV as the response, in one transaction. `date` labels the batch; it does not filter
items. `GET /internal/ach/batches/{id}` (not in PLAN.md section 6) returns the same file again:
without it a lost response would leave items marked as sent that the bank never got.

**Internal auth.** `/internal` takes one platform key (`MATE_INTERNAL_API_KEY`), compared in
constant time. There is no default: unset means every internal request is refused.

**bank-sim** (`go/cmd/bank-sim`) plays the bank. The end of the account number decides: `01` is
returned R01 and `03` R03 before settlement, `91` settles and is returned R01 on `--return-date`
(default: two days after `--date`), anything else settles. It writes:

- results: `line_id,reference,type,outcome,return_code,date,amount,currency`;
- statement: `line_id,date,reference,amount,description`, amount signed as the platform's bank
  account sees it (money in is positive).

A result or statement `line_id` is the batch `line_id` plus `-S` (settled) or `-R` (returned), so it
is unique and the same input always gives the same files. Late returns are in the same two files,
after all the settlements.

**Loading bank files** (`V7__bank_files.sql`). `POST /internal/ach/results` and
`/internal/statements` take the CSV body.

- One file is one transaction. A line that cannot be applied (unknown or never batched item, wrong
  amount, impossible transition, bad format) refuses the whole file and nothing of it is remembered.
- Idempotent twice over: the SHA-256 of the file is unique, and `(file_kind, line_id)` is unique, so
  a line repeated in another file is ignored. A line is judged by its id only, not its content.
- Lines are applied in file order. A return is "before" or "after" settlement by the item's current
  status, so results files must be loaded in the order the bank produced them.

| Result | Deposit entry types | Payout entry type |
|---|---|---|
| settled | `DEPOSIT_SETTLED_CASH`, `DEPOSIT_FUNDS_RELEASED` | `PAYOUT_SETTLED` |
| returned before settlement | `DEPOSIT_RETURNED` | `PAYOUT_RETURNED` |
| returned after settlement | `DEPOSIT_RETURNED_AFTER_SETTLEMENT` | `PAYOUT_RETURNED_AFTER_SETTLEMENT` |

- A late deposit return is the one debit allowed to overdraw a wallet. It locks
  `CUSTOMER_AVAILABLE` first, so a parallel authorization cannot spend the same money, and marks the
  customer `RESTRICTED` if the balance ends below zero. Nothing lifts the restriction yet.
- Loads are serialized with a PostgreSQL advisory lock, so two files cannot deadlock each other. A
  payment holds at most one account lock and a load never locks a payment row, so those two cannot
  deadlock either.
- Events: `deposit.settled`, `deposit.returned`, `payout.settled`, `payout.returned`.

## Reconciliation

`POST /internal/recon/runs?date=` compares the statement lines of a business date with the
`BANK_CASH` postings of that date, by reference and signed amount (money in is positive on both
sides).

**Business date** (`V8__reconciliation.sql`). The bank's date is not the date a file was loaded, so
`journal_entry` got a nullable `business_date`: entries caused by a results line carry that line's
date. An entry without one (none in normal operation touches cash) counts on the UTC date it was
written. Adding the column changes no row, so the journal stays append-only.

**Matching** (`Matcher`, no database): exact matches first, so a wrong line cannot take another
line's posting. Then, for each line left over:

| Line left over | Break |
|---|---|
| repeats a `(reference, amount)` already seen | `DUPLICATE` |
| an unmatched posting has its reference and direction | `AMOUNT_MISMATCH` (one break, both sides) |
| otherwise | `MISSING_IN_LEDGER` |

A posting with no line is `MISSING_IN_BANK`.

**Re-running** is safe. A break is identified by `(date, type, statement line, posting)`, so the
same difference is stored once. An open break a later run no longer finds (the statement arrived in
a second file) becomes `CLEARED`; a `RESOLVED` one stays resolved. A run holds the same advisory
lock as file loading, so it never reads a half-applied day.

**Fault injection.** `bank-sim settle --inject missing-in-bank|missing-in-ledger|amount-mismatch|duplicate`
spoils one thing in the statement and leaves the results file right. The duplicate gets a new line
id: core drops a repeated id, and that is loading idempotency, not a bank error. `go/e2e` runs each
kind through the whole stack and expects exactly one break of that type.

**Limits.** A statement line dated differently from its results line shows as one
`MISSING_IN_BANK` and one `MISSING_IN_LEDGER` on two dates; there is no matching across dates.

## Observability

**Metrics.** Core serves `payments_total{status}`, `recon_breaks_open` and
`webhook_deliveries_dead` at `/actuator/prometheus`. The roadmap also names
`webhook_deliveries_failed_total`: failed attempts happen in the dispatcher and are not all
recorded in the database, so the dispatcher counts them and serves them, with the dead gauge, at
`--metrics-addr` (`:9100/metrics` in Compose, off by default).

- `payments_total` is incremented after commit, so a rollback or a replayed request is not counted.
- The gauges are queries run at scrape time: correct after a restart and across instances.
- Both endpoints are unauthenticated and carry counts only. Production would keep them on a
  management network.

**Correlation id.** `X-Correlation-Id` is taken from the request if it is 1-64 harmless characters,
otherwise generated. Core puts it in the log context (JSON logs), echoes it, and `Outbox` adds it
to the event payload as `correlation_id`, which the dispatcher logs and sends as the same header.
It therefore also appears inside `data` of the webhook body. Events caused by a bank file carry the
id of the request that loaded the file.

## Deviations from PLAN.md

- **2026-12-15, section 5, account lock.** `SELECT ... FOR NO KEY UPDATE` instead of `FOR UPDATE`. With
  `FOR UPDATE`, parallel transitions of different payments of one customer deadlocked and answered 500
  (559 of 640 requests in a stress test, none after the change). The protection against overspending is
  the same; see Concurrency.
