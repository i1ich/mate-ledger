-- Reconciliation of the bank statement against BANK_CASH (roadmap step 18).

-- The bank's business date of the event behind an entry. NULL for entries that did not come from a
-- bank file; reconciliation then takes the UTC date of created_at. Adding a column changes no row,
-- so the journal stays append-only.
ALTER TABLE core.journal_entry ADD COLUMN business_date DATE;

-- A difference between the statement and the ledger. The bank side is a statement line, the ledger
-- side a BANK_CASH posting; a mismatch has both, every other type only one. posting_id has no foreign
-- key: postings can never be deleted anyway, and a key would answer TRUNCATE before the trigger does.
CREATE TABLE core.recon_break (
    id                 UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    business_date      DATE        NOT NULL,
    type               TEXT        NOT NULL,
    reference          TEXT        NOT NULL,
    statement_line_id  TEXT,
    statement_amount   BIGINT,
    posting_id         BIGINT,
    ledger_entry_type  TEXT,
    ledger_amount      BIGINT,
    status             TEXT        NOT NULL DEFAULT 'OPEN',
    resolution_reason  TEXT,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at        TIMESTAMPTZ,

    -- The same difference found by another run is the same break.
    CONSTRAINT recon_break_key UNIQUE NULLS NOT DISTINCT (business_date, type, statement_line_id, posting_id),
    CONSTRAINT recon_break_type_check CHECK (type IN
        ('MISSING_IN_BANK', 'MISSING_IN_LEDGER', 'AMOUNT_MISMATCH', 'DUPLICATE')),
    CONSTRAINT recon_break_status_check CHECK (status IN ('OPEN', 'RESOLVED', 'CLEARED')),
    CONSTRAINT recon_break_reason_when_closed CHECK ((status = 'OPEN') = (resolution_reason IS NULL)),
    CONSTRAINT recon_break_time_when_closed CHECK ((status = 'OPEN') = (resolved_at IS NULL))
);

CREATE INDEX recon_break_open_idx ON core.recon_break (business_date) WHERE status = 'OPEN';
