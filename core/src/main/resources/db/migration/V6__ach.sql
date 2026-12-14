-- ACH-like rail (PLAN.md sections 5 and 6, roadmap step 15).
-- Deposit and payout rows are mutable state; the money they move is in the append-only journal,
-- with the item id as the journal reference.

CREATE TABLE core.ach_batch (
    id             UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    business_date  DATE        NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Line ids in batch files. One sequence for deposits and payouts, so a line id is never reused.
CREATE SEQUENCE core.ach_line_no_seq;

CREATE TABLE core.deposit (
    id              UUID        PRIMARY KEY,
    merchant_id     UUID        NOT NULL,
    customer_id     UUID        NOT NULL,
    amount          BIGINT      NOT NULL,
    currency        CHAR(3)     NOT NULL,
    account_number  TEXT        NOT NULL,
    status          TEXT        NOT NULL,
    return_code     TEXT,
    batch_id        UUID        REFERENCES core.ach_batch (id),
    line_no         BIGINT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT deposit_customer_of_merchant_fkey FOREIGN KEY (customer_id, merchant_id)
        REFERENCES core.customer (id, merchant_id),
    CONSTRAINT deposit_amount_positive CHECK (amount > 0),
    CONSTRAINT deposit_account_number_format CHECK (account_number ~ '^[0-9]{4,17}$'),
    CONSTRAINT deposit_status_check CHECK (status IN ('SUBMITTED', 'SETTLED', 'RETURNED')),
    CONSTRAINT deposit_return_code_only_when_returned CHECK ((status = 'RETURNED') = (return_code IS NOT NULL)),
    CONSTRAINT deposit_line_only_when_batched CHECK ((batch_id IS NULL) = (line_no IS NULL)),
    CONSTRAINT deposit_line_no_key UNIQUE (line_no)
);

CREATE TABLE core.payout (
    id              UUID        PRIMARY KEY,
    merchant_id     UUID        NOT NULL REFERENCES core.merchant (id),
    amount          BIGINT      NOT NULL,
    currency        CHAR(3)     NOT NULL,
    account_number  TEXT        NOT NULL,
    status          TEXT        NOT NULL,
    reject_code     TEXT,
    return_code     TEXT,
    batch_id        UUID        REFERENCES core.ach_batch (id),
    line_no         BIGINT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT payout_amount_positive CHECK (amount > 0),
    CONSTRAINT payout_account_number_format CHECK (account_number ~ '^[0-9]{4,17}$'),
    CONSTRAINT payout_status_check CHECK (status IN ('SUBMITTED', 'REJECTED', 'SETTLED', 'RETURNED')),
    CONSTRAINT payout_reject_code_only_when_rejected CHECK ((status = 'REJECTED') = (reject_code IS NOT NULL)),
    CONSTRAINT payout_return_code_only_when_returned CHECK ((status = 'RETURNED') = (return_code IS NOT NULL)),
    CONSTRAINT payout_line_only_when_batched CHECK ((batch_id IS NULL) = (line_no IS NULL)),
    -- A rejected payout never reaches the bank.
    CONSTRAINT payout_rejected_never_batched CHECK (status <> 'REJECTED' OR batch_id IS NULL),
    CONSTRAINT payout_line_no_key UNIQUE (line_no)
);

CREATE INDEX deposit_unbatched_idx ON core.deposit (created_at) WHERE batch_id IS NULL;
CREATE INDEX payout_unbatched_idx ON core.payout (created_at) WHERE batch_id IS NULL AND status = 'SUBMITTED';
CREATE INDEX deposit_batch_id_idx ON core.deposit (batch_id);
CREATE INDEX payout_batch_id_idx ON core.payout (batch_id);
