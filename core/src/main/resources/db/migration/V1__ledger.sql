-- Double-entry ledger. See PLAN.md section 5.
--
-- Rules enforced here, by PostgreSQL, so no application bug can break them:
--   * every journal entry sums to zero per currency (deferred, checked at COMMIT)
--   * every journal entry has at least two postings (deferred, checked at COMMIT)
--   * journal_entry and posting are append-only (no UPDATE, DELETE or TRUNCATE)
--   * (entry_type, reference) is unique, so the same business event cannot be posted twice
--   * a posting's currency equals its account's currency
--
-- Amounts are BIGINT minor units. Sign convention: debit is positive, credit is negative.

CREATE TABLE core.account (
    id          BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code        TEXT        NOT NULL,
    type        TEXT        NOT NULL,
    owner_type  TEXT        NOT NULL,
    owner_id    UUID,
    currency    CHAR(3)     NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT account_code_check CHECK (code IN (
        'BANK_CASH', 'ACH_RECEIVABLE',
        'CUSTOMER_PENDING', 'CUSTOMER_AVAILABLE', 'CUSTOMER_HELD',
        'MERCHANT_PAYABLE', 'PAYOUT_IN_TRANSIT', 'FEE_REVENUE')),
    -- The type and the kind of owner follow from the code (PLAN.md section 5, account table).
    CONSTRAINT account_type_matches_code CHECK (type = CASE
        WHEN code IN ('BANK_CASH', 'ACH_RECEIVABLE') THEN 'ASSET'
        WHEN code = 'FEE_REVENUE' THEN 'REVENUE'
        ELSE 'LIABILITY' END),
    CONSTRAINT account_owner_matches_code CHECK (owner_type = CASE
        WHEN code LIKE 'CUSTOMER\_%' THEN 'CUSTOMER'
        WHEN code = 'MERCHANT_PAYABLE' THEN 'MERCHANT'
        ELSE 'PLATFORM' END),
    CONSTRAINT account_owner_id_present CHECK ((owner_type = 'PLATFORM') = (owner_id IS NULL)),
    CONSTRAINT account_currency_format CHECK (currency ~ '^[A-Z]{3}$'),
    -- One account of each code per owner and currency. Platform accounts have owner_id NULL,
    -- so NULLs must count as equal here.
    CONSTRAINT account_code_owner_currency_key UNIQUE NULLS NOT DISTINCT (code, owner_type, owner_id, currency),
    -- Target of the composite foreign key from posting, which pins the posting currency.
    CONSTRAINT account_id_currency_key UNIQUE (id, currency)
);

CREATE TABLE core.journal_entry (
    id          BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_type  TEXT        NOT NULL,
    reference   TEXT        NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT journal_entry_type_reference_key UNIQUE (entry_type, reference)
);

CREATE TABLE core.posting (
    id          BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id    BIGINT      NOT NULL REFERENCES core.journal_entry (id),
    account_id  BIGINT      NOT NULL,
    amount      BIGINT      NOT NULL,
    currency    CHAR(3)     NOT NULL,

    CONSTRAINT posting_amount_not_zero CHECK (amount <> 0),
    CONSTRAINT posting_account_currency_fkey FOREIGN KEY (account_id, currency)
        REFERENCES core.account (id, currency)
);

CREATE INDEX posting_entry_id_idx ON core.posting (entry_id);
-- Balance query: SUM(amount) WHERE account_id = ?. INCLUDE makes it an index-only scan.
CREATE INDEX posting_account_id_idx ON core.posting (account_id) INCLUDE (amount);

-- Zero sum -----------------------------------------------------------------------------

CREATE FUNCTION core.check_entry_zero_sum() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    bad_currency CHAR(3);
    bad_sum      BIGINT;
BEGIN
    SELECT currency, sum(amount) INTO bad_currency, bad_sum
    FROM core.posting
    WHERE entry_id = NEW.entry_id
    GROUP BY currency
    HAVING sum(amount) <> 0
    LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'journal entry % does not balance: % sums to %',
                NEW.entry_id, bad_currency, bad_sum
            USING ERRCODE = 'check_violation',
                  CONSTRAINT = 'journal_entry_zero_sum',
                  TABLE = 'posting',
                  SCHEMA = 'core';
    END IF;
    RETURN NULL;
END;
$$;

-- Deferred: postings of one entry are inserted one by one, so the sum is only meaningful
-- once the whole transaction is done.
CREATE CONSTRAINT TRIGGER posting_zero_sum
    AFTER INSERT ON core.posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION core.check_entry_zero_sum();

-- At least two postings -----------------------------------------------------------------
-- The zero-sum trigger lives on posting, so an entry with no postings would never be checked.

CREATE FUNCTION core.check_entry_min_two_postings() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF (SELECT count(*) FROM core.posting WHERE entry_id = NEW.id) < 2 THEN
        RAISE EXCEPTION 'journal entry % (%/%) has fewer than two postings',
                NEW.id, NEW.entry_type, NEW.reference
            USING ERRCODE = 'check_violation',
                  CONSTRAINT = 'journal_entry_min_two_postings',
                  TABLE = 'journal_entry',
                  SCHEMA = 'core';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_entry_min_two_postings
    AFTER INSERT ON core.journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION core.check_entry_min_two_postings();

-- Append-only ---------------------------------------------------------------------------
-- A mistake is fixed with a reversing entry, never by editing history.

CREATE FUNCTION core.reject_journal_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% on %.% is not allowed: the journal is append-only, post a reversing entry',
            TG_OP, TG_TABLE_SCHEMA, TG_TABLE_NAME
        USING ERRCODE = 'restrict_violation',
              CONSTRAINT = 'journal_append_only',
              TABLE = TG_TABLE_NAME,
              SCHEMA = TG_TABLE_SCHEMA;
END;
$$;

CREATE TRIGGER journal_entry_append_only
    BEFORE UPDATE OR DELETE ON core.journal_entry
    FOR EACH ROW EXECUTE FUNCTION core.reject_journal_change();

CREATE TRIGGER journal_entry_no_truncate
    BEFORE TRUNCATE ON core.journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION core.reject_journal_change();

CREATE TRIGGER posting_append_only
    BEFORE UPDATE OR DELETE ON core.posting
    FOR EACH ROW EXECUTE FUNCTION core.reject_journal_change();

CREATE TRIGGER posting_no_truncate
    BEFORE TRUNCATE ON core.posting
    FOR EACH STATEMENT EXECUTE FUNCTION core.reject_journal_change();
