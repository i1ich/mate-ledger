# TODO

## Monitoring (after v0.1; see roadmap step 19)

- **Idempotent requests that fail are not stored.** Only 2xx responses are kept; any 4xx/5xx rolls
  back the key row, so the same key can be retried (docs/design.md, "Idempotency"). Because of
  this we have no record of failed attempts. Add metrics and logs so they are visible:
  - counter of idempotent requests by outcome: `processed`, `replayed`, `reused` (422),
    `rejected` (4xx, rolled back), `failed` (5xx, rolled back), tagged by endpoint;
  - log line with merchant id, key and status for every rolled-back request (no request body);
  - alert on a rising `failed` rate, and on one key being retried many times in a row.
- Cleanup job for `core.idempotency_key` older than 24 h, plus a gauge for the table size.
