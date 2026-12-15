# Specification

What the system does, precisely enough to predict any answer. [PLAN.md](../PLAN.md) holds the decisions,
[design.md](design.md) the reasons; this file holds the rules.

| Schema | Covers | Checked by |
|---|---|---|
| [api/openapi.yaml](../api/openapi.yaml) | requests, responses, error codes, webhook events | every call through the Java tests' HTTP clients (`support/Contract`), `ApiContractTest` |
| [api/bank-files.schema.json](../api/bank-files.schema.json) | batch, results and statement CSV | `ApiContractTest`, also on bank-sim's golden files |
| [db/migration](../core/src/main/resources/db/migration) | stored data | PostgreSQL itself, `LedgerConstraintsTest` |

`ApiContractTest` fails if a documented status, error code or event type does not happen, and a call
through those clients fails on an undocumented one. Not covered: 500, which is not provoked there, 413
(D-5), and the webhook envelope and headers written by Go: the test rebuilds the envelope itself.

Written against v1.0. Where the code does not follow a rule yet, the rule carries a mark such as
**D-3** and is listed under [Known divergences](#known-divergences). What the requirements leave
open is under [Open questions](#open-questions), marked **Q-n**.

## 1. Values

| Value | Rule |
|---|---|
| Amount | whole number of minor units, at least 1 in requests. No upper limit is defined (**D-3**, **Q-3**) |
| Currency | `USD`. Any other non-blank string is 422 `unsupported_currency` |
| Id | UUID; ledger accounts have integer ids |
| Text | at least one visible character where required, no NUL (**D-8**) |
| Timestamp | RFC 3339, UTC |
| Business date | `YYYY-MM-DD`, the bank's date; it is not derived from the clock |
| Balance | natural direction: `SUM` for assets, `-SUM` for liabilities and revenue |

A request body is strict: unknown fields and values of another JSON type are 400. Still lenient: **D-9**, **Q-8**.

## 2. Invariants

| # | Always true | Enforced by |
|---|---|---|
| I-1 | The postings of an entry sum to zero per currency, and there are at least two | deferred triggers |
| I-2 | Journal rows never change or disappear | append-only triggers |
| I-3 | `(entry_type, reference)` is posted at most once | unique constraint |
| I-4 | A posting has its account's currency and a non-zero amount | composite FK, check |
| I-5 | `CUSTOMER_PENDING`, `CUSTOMER_HELD` and `MERCHANT_PAYABLE` are never negative | account lock, then balance check |
| I-6 | `CUSTOMER_AVAILABLE` is negative only after a late deposit return, and then the customer is `RESTRICTED` | same; the return is the one unchecked debit |
| I-7 | `refunded_amount <= captured_amount <= amount` | checks, payment row lock |
| I-8 | A state change, its entries, its one event and the stored response commit together or not at all | one transaction |
| I-9 | `CUSTOMER_HELD` equals the sum of the customer's `AUTHORIZED` payments | follows from section 3; not checked anywhere |
| I-10 | A valid request never fails because of another request running at the same time | one lock order, `FOR NO KEY UPDATE` on accounts |

## 3. State machines

A cell is the new status. `409` is `invalid_state_transition`: nothing changes and no event is written.

### Payment

| Status | authorize | capture | void | refund |
|---|---|---|---|---|
| (new) `CREATED` | `AUTHORIZED` or `DECLINED` | 409 | 409 | 409 |
| `AUTHORIZED` | 409 | `CAPTURED` | `VOIDED` | 409 |
| `CAPTURED` | 409 | 409 | 409 | `PARTIALLY_REFUNDED` or `REFUNDED` |
| `PARTIALLY_REFUNDED` | 409 | 409 | 409 | `PARTIALLY_REFUNDED` or `REFUNDED` |
| `DECLINED`, `VOIDED`, `REFUNDED` | 409 | 409 | 409 | 409 |

- **authorize** declines with `customer_restricted`, else with `insufficient_funds` if the available balance
  is below the amount.
- **capture** of *c* (default: the whole amount) charges `fee = floor((c * 200 + 5000) / 10000)`: 2%,
  rounded half up. The rest of the hold is released at once. A `RESTRICTED` customer's hold can be captured.
- **refund** of *r* (default: all that is left) ends in `REFUNDED` exactly when nothing is left. The
  merchant pays all of *r*; the fee is kept (**Q-1**).
- An authorization never expires (**Q-5**).

### Deposit, payout, customer

| Object | From | On | To |
|---|---|---|---|
| Deposit | new | `POST /v1/deposits` | `SUBMITTED` |
| Payout | new | `POST /v1/payouts`, balance covers it | `SUBMITTED` |
| Payout | new | `POST /v1/payouts`, balance does not cover it | `REJECTED` (final) |
| Both | `SUBMITTED`, in a batch | result `SETTLED` | `SETTLED` |
| Both | `SUBMITTED`, in a batch | result `RETURNED` | `RETURNED` (final), early return |
| Both | `SETTLED` | result `RETURNED` | `RETURNED` (final), late return |
| Customer | `ACTIVE` | late return leaves `CUSTOMER_AVAILABLE` below zero | `RESTRICTED` |
| Customer | `RESTRICTED` | nothing in the API (**Q-4**) | |

Any other result line is 409 and refuses its whole file.

### Delivery and break

| Object | From | On | To |
|---|---|---|---|
| Delivery | new | event copied for an endpoint | `PENDING` |
| Delivery | `PENDING` | claimed when due; `attempts` + 1 | `IN_FLIGHT` |
| Delivery | `IN_FLIGHT` | 2xx | `DELIVERED` (final) |
| Delivery | `IN_FLIGHT` | failure, attempts 1-7 | `PENDING`, after a random wait up to `min(1 h, 1 s * 2^attempts)` |
| Delivery | `IN_FLIGHT` | failure or expired lease, attempt 8 | `DEAD` |
| Delivery | `IN_FLIGHT` | expired lease, attempts 1-7 | claimed again |
| Delivery | `DEAD` | `webhook-dispatcher replay <id>` | `PENDING`, 0 attempts |
| Break | new | found by a run | `OPEN` |
| Break | `OPEN` | resolve with a reason | `RESOLVED` (final, later runs leave it) |
| Break | `OPEN` | a later run does not find it | `CLEARED` |
| Break | `CLEARED` | a later run finds it again | `OPEN` |

## 4. Journal entries

The complete list. The reference is the id of the payment, refund, deposit or payout.

| Entry type | Debit | Credit | Event |
|---|---|---|---|
| `PAYMENT_AUTHORIZED` | `CUSTOMER_AVAILABLE` | `CUSTOMER_HELD` | `payment.authorized` |
| `PAYMENT_VOIDED` | `CUSTOMER_HELD` | `CUSTOMER_AVAILABLE` | `payment.voided` |
| `PAYMENT_CAPTURED` | `CUSTOMER_HELD` | `MERCHANT_PAYABLE`, `FEE_REVENUE` if the fee is not 0 | `payment.captured` |
| `PAYMENT_HOLD_RELEASED` | `CUSTOMER_HELD` | `CUSTOMER_AVAILABLE` | (same event) |
| `PAYMENT_REFUNDED` | `MERCHANT_PAYABLE` | `CUSTOMER_AVAILABLE` | `payment.refunded` |
| `DEPOSIT_SUBMITTED` | `ACH_RECEIVABLE` | `CUSTOMER_PENDING` | `deposit.submitted` |
| `DEPOSIT_SETTLED_CASH` | `BANK_CASH` | `ACH_RECEIVABLE` | `deposit.settled` |
| `DEPOSIT_FUNDS_RELEASED` | `CUSTOMER_PENDING` | `CUSTOMER_AVAILABLE` | (same event) |
| `DEPOSIT_RETURNED` | `CUSTOMER_PENDING` | `ACH_RECEIVABLE` | `deposit.returned` |
| `DEPOSIT_RETURNED_AFTER_SETTLEMENT` | `CUSTOMER_AVAILABLE` | `BANK_CASH` | `deposit.returned` |
| `PAYOUT_SUBMITTED` | `MERCHANT_PAYABLE` | `PAYOUT_IN_TRANSIT` | `payout.submitted` |
| `PAYOUT_SETTLED` | `PAYOUT_IN_TRANSIT` | `BANK_CASH` | `payout.settled` |
| `PAYOUT_RETURNED` | `PAYOUT_IN_TRANSIT` | `MERCHANT_PAYABLE` | `payout.returned` |
| `PAYOUT_RETURNED_AFTER_SETTLEMENT` | `BANK_CASH` | `MERCHANT_PAYABLE` | `payout.returned` |

Events without an entry: `payment.created`, `payment.declined`, `payout.rejected`.

## 5. Which error wins

A request that is wrong in several ways gets the first that applies:

1. 401 `unauthorized`
2. 400 `missing_idempotency_key` (absent, blank or longer than 255)
3. 413 `http_413`: body over 1 MiB (**D-5**)
4. 422 `idempotency_key_reused`, or the stored response is replayed
5. 400 `validation_error`: path, query, body
6. the operation's own checks, in this order:

| Operation | Checks |
|---|---|
| create payment, deposit | 422 `unsupported_currency`, 404 customer |
| payout | 422 `unsupported_currency`, then `REJECTED` (201) |
| authorize | 404, 409 state, then `DECLINED` (200) |
| capture | 404, 409 state, 422 `amount_exceeds_authorized` |
| refund | 404, 409 state, 422 `amount_exceeds_refundable`, 409 `insufficient_merchant_balance` |
| results file | 400 for any malformed line; then per line: 422 `unknown_reference`, 422 `result_mismatch`, 409 state |
| resolve break | 404, 409 state |

Steps 3 and 4 do not apply to `POST /v1/merchants`, steps 2-4 not to `/internal`. Something owned by another
merchant is 404. A path outside the API is 401 without a key and 404 `http_404` with one.

## 6. Idempotency

The key belongs to the merchant and covers the method, the path and the JSON value of the body (**D-4**).

| Stored row | Request | Answer |
|---|---|---|
| none | succeeds (2xx, including `DECLINED` and `REJECTED`) | processed; response stored |
| none | 4xx or 5xx | nothing stored; the key is free |
| same request | | stored status and JSON value, `Idempotent-Replayed: true`; not processed |
| other request | | 422 `idempotency_key_reused` |
| being processed | | waits, then one of the above |

An empty body and `{}` are different requests. Keys do not expire (**Q-6**). Bank files are idempotent by
their SHA-256 and by `(file kind, line_id)`; building a batch is not idempotent (**D-6**).

## 7. Events

- An endpoint gets its merchant's events whose transaction started at or after its registration.
- An event not copied within 7 days is never delivered.
- At least once, in no order. Each attempt is signed afresh.
- One event per state change, carrying the object right after it.

## 8. Reconciliation

For one business date: statement lines against `BANK_CASH` postings by reference and signed amount.

1. A line with an equal posting matches it.
2. A remaining line that repeats a `(reference, amount)` is `DUPLICATE`.
3. A remaining line with an unmatched posting of the same reference and sign is `AMOUNT_MISMATCH`.
4. Any other remaining line is `MISSING_IN_LEDGER`, any remaining posting `MISSING_IN_BANK`.

A posting without a business date counts on the UTC date it was written. Dates are never matched with
each other.

## Known divergences

Where the code breaks a rule above. D-1 (deadlocks) and D-2 (lenient JSON) are fixed. "Seen" was reproduced against the running application on 2026-12-15;
"read" was found in the code.

| # | Severity | What happens | Evidence | Fix |
|---|---|---|---|---|
| D-3 | medium | No upper limit on amounts. A capture above 2^63 / 200 is a 500, so such a hold can only be voided or captured in part; a wallet whose total passes 2^63 answers 500 to every balance read and authorization | seen | a maximum per amount (Q-3) |
| D-4 | medium | `IdempotencyFilter` tests the raw path, the router the decoded one: `POST /%761/payments` creates a payment on every retry of one key | seen | match the filter on the parsed path |
| D-5 | low | 413 is Spring's default JSON, not `application/problem+json`, and has no `code` | seen | answer through `ApiExceptionHandler` |
| D-6 | medium | If the response of `POST /internal/ach/batches` is lost, so is the batch id. Its items are marked as sent and no endpoint lists batches; design.md says `GET /internal/ach/batches/{id}` covers this | read | `GET /internal/ach/batches?date=` |
| D-7 | low | `GET /internal/recon/breaks?status=FOO` is 200 with an empty list, which reads as "no breaks" | seen | an enum parameter |
| D-8 | low | `\u0000` in a text field is a 500 | seen | validate text |
| D-9 | low | Parsing is looser than the schemas: `1-1-1-1-1` is a UUID, `+5` and `007` are amounts in bank files, a number is accepted as a name | seen for the UUID and the name, read for the files | stricter parsers |
| D-10 | low | `mate.fees.capture-bps` accepts up to 10000, but a fee equal to the captured amount makes a zero posting and a 500. Not reachable with 200 | read | skip a zero merchant posting, or lower the limit |
| D-11 | docs | design.md does not list it as a deviation, but replay is a command and not an endpoint (PLAN.md step 13) | read | record it |

### Rules the database does not check

The application follows these; PostgreSQL would accept a violation. Candidates for a migration:

- `journal_entry.entry_type` and `outbox_event.event_type` are free text (tests post their own entry types);
- payment status against its amounts, for example `CAPTURED` with `captured_amount = 0`;
- the sum of `payment_refund` against `payment.refunded_amount`;
- `idempotency_key` committed without a response;
- `bank_file_line`: outcome and return code only on results lines, and the code only with `RETURNED`;
- `webhook_endpoint`: previous secret and its expiry only together.

## Open questions

The requirements do not decide these. "Today" is what v1.0 does.

| # | Question | Today | Suggestion |
|---|---|---|---|
| Q-1 | How is a merchant's only sale refunded in full? PLAN.md section 5 credits 98 on capture and debits 100 on refund, and also forbids overspending | 409 until the merchant has 2 from elsewhere | allow a limited negative `MERCHANT_PAYABLE`, or return the fee on a full refund |
| Q-2 | How long an outage must webhooks survive without a person? "A merchant outage does not lose webhooks" gives no number | about 4 minutes at most, then `DEAD` and a replay by hand, one id at a time | state a target such as 24 h and derive base and attempts from it; replay by endpoint |
| Q-3 | What is the largest amount? | none (D-3) | a limit per operation, for example 10^12 minor units |
| Q-4 | What lifts `RESTRICTED`? | SQL by hand (runbook) | an `/internal` operation with a reason, allowed once the balance is not negative |
| Q-5 | When does an authorization expire? | never: the customer's money stays held until the merchant acts | void automatically after a fixed time, for example 7 days |
| Q-6 | How long is an idempotency key valid? The roadmap says 24 h, the job is not built | for ever | 24 h, and state it in the API |
| Q-7 | What if the bank never answers an item? | `SUBMITTED` for ever, with no alert | an age limit and a metric |
| Q-8 | Is `{"amount": null}` the same as leaving the amount out? | yes, the full amount; the schema says no | 400 |
| Q-9 | What if a known `line_id` arrives with other content? | ignored and counted in `ignored` | refuse the file: it is a bank error |
| Q-10 | Which currency is a statement line? The file has no column for it | taken as USD | add the column before a second currency |
| Q-11 | Can a movement the bank dates a day later be matched? | no: two breaks, on two dates | a matching window of n days |
