-- Transactional outbox (PLAN.md section 7, step 8).
--
-- A row is written in the same transaction as the state change it describes, so an event exists
-- if and only if the change committed. Nothing is sent from core: the Go dispatcher reads this
-- table (step 10) and copies new rows into its own delivery table.
CREATE TABLE core.outbox_event (
    id              UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_type  TEXT        NOT NULL,
    aggregate_id    TEXT        NOT NULL,
    -- e.g. payment.authorized, payment.captured
    event_type      TEXT        NOT NULL,
    payload         JSONB       NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- The dispatcher scans a recent time window, not "id greater than the last seen"
-- (a late commit would be skipped), so it needs an index on created_at.
CREATE INDEX outbox_event_created_at_idx ON core.outbox_event (created_at);
CREATE INDEX outbox_event_aggregate_idx ON core.outbox_event (aggregate_type, aggregate_id);
