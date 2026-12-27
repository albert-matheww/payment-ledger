-- Payments on top of the ledger core.

CREATE TABLE tenant_settings (
    tenant_id      uuid    PRIMARY KEY REFERENCES tenants (id),
    gateway        text    NOT NULL DEFAULT 'mock',
    fee_bps        integer NOT NULL DEFAULT 200 CHECK (fee_bps >= 0 AND fee_bps < 10000),
    -- Plain text is acceptable for test mode only; production would encrypt it.
    webhook_secret text    NOT NULL
);

-- Looked up before we know which company is calling, so it has no row-level
-- security. Only hashes are stored.
CREATE TABLE api_keys (
    key_hash   text        PRIMARY KEY,
    tenant_id  uuid        NOT NULL REFERENCES tenants (id),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE payments (
    id                 uuid        PRIMARY KEY,
    tenant_id          uuid        NOT NULL REFERENCES tenants (id),
    idempotency_key    text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    request_hash       text        NOT NULL,
    merchant           text        NOT NULL CHECK (merchant ~ '^[a-z0-9_-]{1,40}$'),
    amount             bigint      NOT NULL CHECK (amount > 0),
    fee                bigint      NOT NULL CHECK (fee >= 0 AND fee < amount),
    status             text        NOT NULL DEFAULT 'PENDING'
                       CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'EXPIRED')),
    failure_reason     text,
    gateway            text        NOT NULL,
    gateway_ref        text,
    gateway_payment_id text,
    expires_at         timestamptz NOT NULL,
    created_at         timestamptz NOT NULL DEFAULT now(),
    updated_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (gateway, gateway_ref)
);

-- A payment never moves backwards. A late success is allowed, because the
-- customer's money did arrive and must be recorded.
CREATE FUNCTION check_payment_transition() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.status <> NEW.status AND NOT (
           (OLD.status = 'PENDING' AND NEW.status IN ('SUCCEEDED', 'FAILED', 'EXPIRED'))
        OR (OLD.status IN ('FAILED', 'EXPIRED') AND NEW.status = 'SUCCEEDED')
    ) THEN
        RAISE EXCEPTION 'payment cannot go from % to %', OLD.status, NEW.status
            USING ERRCODE = 'LG008';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER payments_transition
    BEFORE UPDATE ON payments
    FOR EACH ROW EXECUTE FUNCTION check_payment_transition();

ALTER TABLE tenant_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenant_settings FORCE  ROW LEVEL SECURITY;
ALTER TABLE payments        ENABLE ROW LEVEL SECURITY;
ALTER TABLE payments        FORCE  ROW LEVEL SECURITY;

CREATE POLICY own_tenant ON tenant_settings
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON payments
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());

-- Work queues. Background workers read them across companies, then select the
-- company before touching any of its data.
CREATE TABLE webhook_inbox (
    id              bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    gateway         text        NOT NULL,
    event_id        text        NOT NULL,
    body            text        NOT NULL,
    received_at     timestamptz NOT NULL DEFAULT now(),
    processed_at    timestamptz,
    outcome         text,
    attempts        integer     NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    last_error      text,
    UNIQUE (tenant_id, gateway, event_id)
);
CREATE INDEX webhook_inbox_due_idx ON webhook_inbox (next_attempt_at) WHERE processed_at IS NULL;

CREATE TABLE payment_checks (
    payment_id uuid        PRIMARY KEY REFERENCES payments (id),
    tenant_id  uuid        NOT NULL REFERENCES tenants (id),
    check_at   timestamptz NOT NULL
);
CREATE INDEX payment_checks_due_idx ON payment_checks (check_at);

-- The mock gateway's own records. They stand in for an outside company's
-- database, which the sweeper can ask about an order.
CREATE TABLE mock_orders (
    ref         text   PRIMARY KEY,
    tenant_id   uuid   NOT NULL,
    amount      bigint NOT NULL,
    status      text   NOT NULL DEFAULT 'CREATED' CHECK (status IN ('CREATED', 'PAID')),
    payment_ref text
);

GRANT SELECT, INSERT ON tenant_settings, api_keys TO ledger_app;
GRANT SELECT, INSERT ON payments TO ledger_app;
GRANT UPDATE (status, failure_reason, gateway_ref, gateway_payment_id, updated_at)
    ON payments TO ledger_app;
GRANT SELECT, INSERT, UPDATE ON webhook_inbox, mock_orders TO ledger_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON payment_checks TO ledger_app;
