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

## Concurrency

TBD in step 6.

## Idempotency

TBD in step 7.

## Webhooks

TBD in steps 10-14.

## ACH and reconciliation

TBD in steps 15-18.

## Deviations from PLAN.md

None yet.
