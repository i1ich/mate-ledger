# Runbook

What to do when something needs a person. Commands assume the Compose stack; `make psql` opens
the database, and `/internal` calls take the key in `MATE_INTERNAL_API_KEY` (Compose:
`dev-internal-key`).

## Where to look

| Signal | Where | Meaning |
|---|---|---|
| `webhook_deliveries_dead` | core `/actuator/prometheus`, dispatcher `:9100/metrics` | merchants are missing events |
| `webhook_deliveries_failed_total` | dispatcher `:9100/metrics` | a rising rate means an endpoint is failing now |
| `recon_breaks_open` | core `/actuator/prometheus` | the ledger and the bank disagree |
| `payments_total{status}` | core `/actuator/prometheus` | a jump in `DECLINED` is worth a look |

Counters start from zero when a process restarts; the gauges are read from the database.

To follow one request, take its `X-Correlation-Id` (in the response, and in the webhook headers) and
search both logs:

```bash
docker compose logs core webhook-dispatcher | grep <correlation id>
```

## Dead webhook deliveries

```sql
SELECT d.id, d.attempts, d.last_error, w.url, e.event_type, e.created_at
FROM webhooks.delivery d
JOIN core.outbox_event e ON e.id = d.event_id
JOIN core.webhook_endpoint w ON w.id = d.endpoint_id
WHERE d.status = 'DEAD'
ORDER BY e.created_at;
```

`last_error` says why: an HTTP status, a timeout, or "not a public address" (the endpoint resolves
to a private address, which the merchant has to change). Once the endpoint works, replay each one:

```bash
docker compose run --rm webhook-dispatcher replay <delivery id>
```

The merchant may have received an event already; they deduplicate by `id`.

## Deliveries stuck `IN_FLIGHT`

```sql
SELECT id, attempts, lease_until FROM webhooks.delivery
WHERE status = 'IN_FLIGHT' AND lease_until < now() - interval '1 minute';
```

A running dispatcher picks these up by itself (or buries them as `DEAD` after the last attempt).
Rows here mean that no dispatcher is running or it cannot reach the database:

```bash
docker compose ps webhook-dispatcher
```

```bash
docker compose logs --tail=100 webhook-dispatcher
```

Do not edit the rows by hand: start the dispatcher.

## Open reconciliation breaks

```bash
curl -s -H "Authorization: Bearer $MATE_INTERNAL_API_KEY" "http://localhost:8080/internal/recon/breaks?status=OPEN"
```

First run the reconciliation again for that date: a statement that arrived in a later file clears
the break by itself.

```bash
curl -s -X POST -H "Authorization: Bearer $MATE_INTERNAL_API_KEY" "http://localhost:8080/internal/recon/runs?date=2026-01-05"
```

What is left:

| Type | Look for | Usual action |
|---|---|---|
| `MISSING_IN_BANK` | was the whole statement loaded? does the bank date the movement differently? | load the missing file, or ask the bank |
| `MISSING_IN_LEDGER` | was the results file for that day loaded? is it a bank fee or a stranger's transfer? | load the results file, or book a correcting entry |
| `AMOUNT_MISMATCH` | the batch file and the results line of the same reference | ask the bank which amount is right |
| `DUPLICATE` | did the money really move twice? | if yes, the bank has to reverse one; if not, their report is wrong |

```sql
SELECT e.entry_type, e.business_date, a.code, p.amount
FROM core.journal_entry e
JOIN core.posting p ON p.entry_id = e.id
JOIN core.account a ON a.id = p.account_id
WHERE e.reference = '<reference of the break>'
ORDER BY e.id, p.id;
```

The journal is append-only: a wrong amount is fixed with a reversing entry, never by editing. There
is no endpoint for manual entries yet. Close the break with what was found (the reason is required):

```bash
curl -s -X POST -H "Authorization: Bearer $MATE_INTERNAL_API_KEY" -H "Content-Type: application/json" -d '{"reason": "bank fee, confirmed by the bank"}' "http://localhost:8080/internal/recon/breaks/<id>/resolve"
```

## Restricted customers

A deposit returned after its money was spent leaves the wallet below zero. The customer is
`RESTRICTED`: authorizations are declined, deposits are still accepted.

```sql
SELECT c.id, c.merchant_id, c.name, -sum(p.amount) AS available
FROM core.customer c
JOIN core.account a ON a.owner_id = c.id AND a.code = 'CUSTOMER_AVAILABLE'
LEFT JOIN core.posting p ON p.account_id = a.id
WHERE c.status = 'RESTRICTED'
GROUP BY c.id;
```

Nothing lifts the restriction automatically. Once a deposit has brought the balance back to zero or
above, and whoever owns the risk agrees:

```sql
UPDATE core.customer SET status = 'ACTIVE' WHERE id = '<customer id>';
```
