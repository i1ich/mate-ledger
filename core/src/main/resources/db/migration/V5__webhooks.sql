-- Webhook delivery (roadmap step 10). Core owns the schema; the Go dispatcher works in it.

-- The dispatcher routes an event to its merchant's endpoints, so the merchant is a column of its
-- own instead of something dug out of the payload.
ALTER TABLE core.outbox_event ADD COLUMN merchant_id UUID REFERENCES core.merchant (id);
UPDATE core.outbox_event SET merchant_id = (payload -> 'payment' ->> 'merchant_id')::uuid;
ALTER TABLE core.outbox_event ALTER COLUMN merchant_id SET NOT NULL;

CREATE TABLE core.webhook_endpoint (
    id                          UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id                 UUID        NOT NULL REFERENCES core.merchant (id),
    url                         TEXT        NOT NULL,
    -- Stored as is: HMAC signing (step 12) needs the secret itself, not a hash of it.
    secret                      TEXT        NOT NULL,
    previous_secret             TEXT,
    previous_secret_expires_at  TIMESTAMPTZ,
    created_at                  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX webhook_endpoint_merchant_id_idx ON core.webhook_endpoint (merchant_id);

CREATE SCHEMA webhooks;

CREATE TABLE webhooks.delivery (
    id               UUID        PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id         UUID        NOT NULL REFERENCES core.outbox_event (id),
    endpoint_id      UUID        NOT NULL REFERENCES core.webhook_endpoint (id),
    status           TEXT        NOT NULL DEFAULT 'PENDING',
    attempts         INTEGER     NOT NULL DEFAULT 0,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- While IN_FLIGHT: until when the claiming dispatcher owns the row.
    lease_until      TIMESTAMPTZ,
    last_error       TEXT,

    -- One delivery per event and endpoint, however many dispatchers copy at once.
    CONSTRAINT delivery_event_endpoint_key UNIQUE (event_id, endpoint_id),
    CONSTRAINT delivery_status_check CHECK (status IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'DEAD')),
    CONSTRAINT delivery_lease_only_in_flight CHECK ((status = 'IN_FLIGHT') = (lease_until IS NOT NULL))
);

-- What the claim query scans; delivered and dead rows stay out of it.
CREATE INDEX delivery_due_idx ON webhooks.delivery (next_attempt_at)
    WHERE status IN ('PENDING', 'IN_FLIGHT');

-- Group role with everything the dispatcher may do. Each environment creates its own login user
-- in this role, so no password lives in a migration.
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'webhook_dispatcher') THEN
        CREATE ROLE webhook_dispatcher NOLOGIN;
    END IF;
END
$$;

GRANT USAGE ON SCHEMA core, webhooks TO webhook_dispatcher;
GRANT SELECT ON core.outbox_event, core.webhook_endpoint TO webhook_dispatcher;
GRANT SELECT, INSERT, UPDATE, DELETE ON webhooks.delivery TO webhook_dispatcher;
