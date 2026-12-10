# mate-ledger

> A learning project: a simulated payments core. It does not process real money.

Payments core built from scratch: double-entry ledger, idempotent payment API, signed webhooks
with retries, simulated ACH rail and bank reconciliation. Java 21, Spring Boot, PostgreSQL, Go.

**Status:** in progress. See [PLAN.md](PLAN.md) for the design and
[docs/roadmap.md](docs/roadmap.md) for the build order and acceptance criteria.

## What it proves

1. Money is never created or lost: every journal entry sums to zero.
2. A retried request never moves money twice.
3. Two parallel payments cannot spend the same balance.
4. A merchant outage does not lose webhooks.
5. Differences between the ledger and the bank are found and explained.

## Run locally

```bash
make db-up   # PostgreSQL 17 in Docker
make test    # Java tests (from step 1)
```

## License

[MIT](LICENSE)
