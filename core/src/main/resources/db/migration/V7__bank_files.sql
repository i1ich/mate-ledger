-- Files received from the bank (roadmap step 17). Two guards make loading idempotent:
-- the same file (by SHA-256) is skipped as a whole, and a line already seen in another file of the
-- same kind is skipped on its own.

CREATE TABLE core.bank_file (
    id           UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    file_kind    TEXT        NOT NULL,
    sha256       BYTEA       NOT NULL,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT bank_file_sha256_key UNIQUE (sha256),
    CONSTRAINT bank_file_kind_check CHECK (file_kind IN ('RESULTS', 'STATEMENT')),
    -- Target of the composite FK from the lines.
    CONSTRAINT bank_file_id_kind_key UNIQUE (id, file_kind)
);

CREATE TABLE core.bank_file_line (
    file_kind      TEXT    NOT NULL,
    line_id        TEXT    NOT NULL,
    file_id        UUID    NOT NULL,
    reference      TEXT    NOT NULL,
    -- The bank's business date; reconciliation (step 18) matches by it.
    business_date  DATE    NOT NULL,
    -- Statement lines: signed as the platform's bank account sees them. Result lines: positive.
    amount         BIGINT  NOT NULL,
    -- Result lines only.
    outcome        TEXT,
    return_code    TEXT,
    -- Statement lines only.
    description    TEXT,

    CONSTRAINT bank_file_line_pkey PRIMARY KEY (file_kind, line_id),
    CONSTRAINT bank_file_line_file_fkey FOREIGN KEY (file_id, file_kind)
        REFERENCES core.bank_file (id, file_kind)
);

CREATE INDEX bank_file_line_date_idx ON core.bank_file_line (file_kind, business_date);
CREATE INDEX bank_file_line_file_idx ON core.bank_file_line (file_id);
