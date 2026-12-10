# mate-ledger: notes for Claude Code

- Design and fixed decisions: `PLAN.md` (sections 3 and 5 are binding). Build order, tests and
  acceptance criteria: `docs/roadmap.md`. Tick roadmap checkboxes in the same commit as the work.
- Work one evening at a time; stop at the end of the evening the user asked for.
- Write the test for each acceptance criterion first. Tests use real PostgreSQL 17 via
  Testcontainers; ledger invariant tests must actually commit (deferred triggers fire at commit).
- One commit per numbered step, Conventional Commits, message as given in the roadmap.
- Money: `BIGINT` minor units + currency code. Journal tables are append-only. Balances come from
  postings. No HTTP calls inside a database transaction. Only the `ledger` package writes postings.
- If a decision in PLAN.md does not work, explain why and ask before changing it; record any
  approved deviation in `docs/design.md`.
- Check current stable dependency versions instead of relying on memory.
