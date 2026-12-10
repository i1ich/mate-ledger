# Design notes

Decisions are fixed in [PLAN.md](../PLAN.md) sections 3 and 5. This file records **why**, the
details chosen during implementation, and any deviation (each deviation needs a dated entry).

## Versions

Filled in Evening 0 after checking current stable releases.

| Component | Version | Checked on |
|---|---|---|
| Java | 21 | |
| Spring Boot | 4.2.x | |
| PostgreSQL | 17 | |
| Flyway | | |
| Testcontainers | | |
| Go | | |
| pgx | v5 | |

## Ledger

- Sign convention: debit positive, credit negative. Balance shown to users: TBD in step 3.
- Invariants enforced by PostgreSQL: zero sum (deferred), at least two postings, append-only,
  unique `(entry_type, reference)`.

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
