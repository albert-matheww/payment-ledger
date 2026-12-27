-- Refunds, merchant payouts and reconciliation.

ALTER TABLE payments ADD UNIQUE (tenant_id, id);
-- The gateway report that confirmed the money reached the bank.
ALTER TABLE payments ADD COLUMN settled_report text;
GRANT UPDATE (settled_report) ON payments TO ledger_app;

CREATE TABLE refunds (
    id              uuid        PRIMARY KEY,
    tenant_id       uuid        NOT NULL,
    payment_id      uuid        NOT NULL,
    idempotency_key text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    request_hash    text        NOT NULL,
    amount          bigint      NOT NULL CHECK (amount > 0),
    -- The part of the platform fee given back with this refund.
    fee_share       bigint      NOT NULL CHECK (fee_share >= 0 AND fee_share <= amount),
    status          text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PROCESSED', 'FAILED')),
    gateway_ref     text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, payment_id) REFERENCES payments (tenant_id, id)
);
CREATE INDEX refunds_payment_idx ON refunds (payment_id);

CREATE TABLE payouts (
    id              uuid        PRIMARY KEY,
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    merchant        text        NOT NULL,
    idempotency_key text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    request_hash    text        NOT NULL,
    amount          bigint      NOT NULL CHECK (amount > 0),
    status          text        NOT NULL DEFAULT 'PROCESSING' CHECK (status IN ('PROCESSING', 'PROCESSED', 'REJECTED')),
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE reconciliations (
    tenant_id    uuid        NOT NULL REFERENCES tenants (id),
    report_id    text        NOT NULL CHECK (length(report_id) BETWEEN 1 AND 100),
    request_hash text        NOT NULL,
    status       text        NOT NULL CHECK (status IN ('CLOSED', 'BLOCKED')),
    result       jsonb       NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, report_id)
);

-- A finished refund or payout stays finished.
CREATE FUNCTION forbid_reopening() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    IF OLD.status <> NEW.status AND OLD.status NOT IN ('PENDING', 'PROCESSING') THEN
        RAISE EXCEPTION '% cannot go from % to %', TG_TABLE_NAME, OLD.status, NEW.status
            USING ERRCODE = 'LG008';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER refunds_final BEFORE UPDATE ON refunds FOR EACH ROW EXECUTE FUNCTION forbid_reopening();
CREATE TRIGGER payouts_final BEFORE UPDATE ON payouts FOR EACH ROW EXECUTE FUNCTION forbid_reopening();

ALTER TABLE refunds         ENABLE ROW LEVEL SECURITY;
ALTER TABLE refunds         FORCE  ROW LEVEL SECURITY;
ALTER TABLE payouts         ENABLE ROW LEVEL SECURITY;
ALTER TABLE payouts         FORCE  ROW LEVEL SECURITY;
ALTER TABLE reconciliations ENABLE ROW LEVEL SECURITY;
ALTER TABLE reconciliations FORCE  ROW LEVEL SECURITY;

CREATE POLICY own_tenant ON refunds
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON payouts
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON reconciliations
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());

-- Work queue for refunds still waiting for an answer.
CREATE TABLE refund_checks (
    refund_id uuid        PRIMARY KEY REFERENCES refunds (id),
    tenant_id uuid        NOT NULL REFERENCES tenants (id),
    check_at  timestamptz NOT NULL
);

CREATE TABLE mock_refunds (
    ref         text   PRIMARY KEY,
    refund_id   uuid   NOT NULL,
    payment_ref text   NOT NULL,
    amount      bigint NOT NULL,
    status      text   NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PROCESSED', 'FAILED'))
);

GRANT SELECT, INSERT ON refunds, payouts, reconciliations TO ledger_app;
GRANT UPDATE (status, gateway_ref, updated_at) ON refunds TO ledger_app;
GRANT UPDATE (status, updated_at) ON payouts TO ledger_app;
GRANT UPDATE (request_hash, status, result) ON reconciliations TO ledger_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON refund_checks TO ledger_app;
GRANT SELECT, INSERT, UPDATE ON mock_refunds TO ledger_app;
