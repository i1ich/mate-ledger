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
