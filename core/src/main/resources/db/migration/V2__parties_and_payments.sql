-- Merchants, customers and payments (PLAN.md section 6).
-- Payment rows are mutable state; every money movement they cause is an append-only journal entry.

CREATE TABLE core.merchant (
    id            UUID        PRIMARY KEY,
    name          TEXT        NOT NULL,
    -- SHA-256 of the API key. The key is 256 random bits, so a fast hash is enough: there is
    -- nothing to brute-force, unlike a human password.
    api_key_hash  BYTEA       NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT merchant_api_key_hash_key UNIQUE (api_key_hash)
);

CREATE TABLE core.customer (
    id           UUID        PRIMARY KEY,
    -- A customer belongs to the merchant that created it; only that merchant can charge it.
    merchant_id  UUID        NOT NULL REFERENCES core.merchant (id),
    name         TEXT        NOT NULL,
    status       TEXT        NOT NULL DEFAULT 'ACTIVE',
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT customer_status_check CHECK (status IN ('ACTIVE', 'RESTRICTED')),
    -- Target of the composite FK from payment: the payment's customer must be the merchant's.
    CONSTRAINT customer_id_merchant_key UNIQUE (id, merchant_id)
);

CREATE TABLE core.payment (
    id               UUID        PRIMARY KEY,
    merchant_id      UUID        NOT NULL REFERENCES core.merchant (id),
    customer_id      UUID        NOT NULL,
    amount           BIGINT      NOT NULL,
    currency         CHAR(3)     NOT NULL,
    description      TEXT,
    status           TEXT        NOT NULL,
    decline_code     TEXT,
    captured_amount  BIGINT      NOT NULL DEFAULT 0,
    fee_amount       BIGINT      NOT NULL DEFAULT 0,
    refunded_amount  BIGINT      NOT NULL DEFAULT 0,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT payment_customer_of_merchant_fkey FOREIGN KEY (customer_id, merchant_id)
        REFERENCES core.customer (id, merchant_id),
    CONSTRAINT payment_status_check CHECK (status IN (
        'CREATED', 'AUTHORIZED', 'DECLINED', 'CAPTURED', 'VOIDED', 'PARTIALLY_REFUNDED', 'REFUNDED')),
    CONSTRAINT payment_amount_positive CHECK (amount > 0),
    CONSTRAINT payment_captured_within_amount CHECK (captured_amount BETWEEN 0 AND amount),
    CONSTRAINT payment_fee_within_captured CHECK (fee_amount BETWEEN 0 AND captured_amount),
    CONSTRAINT payment_refunded_within_captured CHECK (refunded_amount BETWEEN 0 AND captured_amount),
    CONSTRAINT payment_decline_only_when_declined CHECK ((status = 'DECLINED') = (decline_code IS NOT NULL))
);

CREATE INDEX payment_merchant_id_idx ON core.payment (merchant_id);
CREATE INDEX payment_customer_id_idx ON core.payment (customer_id);

-- One row per refund. Its id is the journal reference of the PAYMENT_REFUNDED entry, so each
-- refund is posted exactly once even when a payment has several partial refunds.
CREATE TABLE core.payment_refund (
    id          UUID        PRIMARY KEY,
    payment_id  UUID        NOT NULL REFERENCES core.payment (id),
    amount      BIGINT      NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT payment_refund_amount_positive CHECK (amount > 0)
);

CREATE INDEX payment_refund_payment_id_idx ON core.payment_refund (payment_id);

-- Platform accounts for the MVP currency.
INSERT INTO core.account (code, type, owner_type, owner_id, currency) VALUES
    ('BANK_CASH',         'ASSET',     'PLATFORM', NULL, 'USD'),
    ('ACH_RECEIVABLE',    'ASSET',     'PLATFORM', NULL, 'USD'),
    ('PAYOUT_IN_TRANSIT', 'LIABILITY', 'PLATFORM', NULL, 'USD'),
    ('FEE_REVENUE',       'REVENUE',   'PLATFORM', NULL, 'USD')
ON CONFLICT ON CONSTRAINT account_code_owner_currency_key DO NOTHING;
