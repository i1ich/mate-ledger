-- Idempotency keys for /v1 writes (PLAN.md section 6, roadmap step 7).
--
-- The row is inserted at the start of the request, in the same transaction as the business change
-- and the stored response, so all three commit together or not at all. A concurrent request with
-- the same key waits on the unique index until that transaction ends: then it either sees the
-- committed row (and replays it) or, after a rollback, gets to insert its own.
CREATE TABLE core.idempotency_key (
    merchant_id      UUID        NOT NULL REFERENCES core.merchant (id),
    key              TEXT        NOT NULL,
    -- SHA-256 of method + path + canonical JSON body.
    request_hash     BYTEA       NOT NULL,
    -- Filled in before commit. A committed row always has them; they are NULL only while the
    -- owning transaction is still open (and nobody else can see the row then).
    response_status  INTEGER,
    response_body    JSONB,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT idempotency_key_pkey PRIMARY KEY (merchant_id, key),
    CONSTRAINT idempotency_key_length CHECK (char_length(key) BETWEEN 1 AND 255)
);

-- For the 24 h cleanup job (not part of v0.1; see docs/design.md).
CREATE INDEX idempotency_key_created_at_idx ON core.idempotency_key (created_at);
