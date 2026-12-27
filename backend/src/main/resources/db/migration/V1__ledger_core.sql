-- Double-entry ledger core.
--
-- Sign convention: a posting amount is in paise; positive = debit, negative = credit.
-- Every journal entry sums to zero.
--
-- The application role (ledger_app) can read its own company's rows but cannot
-- write to the ledger tables directly. All writes go through open_account() and
-- post_entry(), so the rules below cannot be skipped by a bug in the service.

-- The company the current transaction is acting for. NULL means "nobody",
-- which matches no rows: forgetting to set it fails closed.
CREATE FUNCTION app_tenant() RETURNS uuid
    LANGUAGE sql STABLE
AS $$ SELECT nullif(current_setting('app.tenant_id', true), '')::uuid $$;

CREATE TABLE tenants (
    id         uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    name       text        NOT NULL CHECK (length(trim(name)) > 0),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE accounts (
    id           bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id    uuid        NOT NULL REFERENCES tenants (id),
    code         text        NOT NULL CHECK (length(code) BETWEEN 1 AND 100),
    type         text        NOT NULL CHECK (type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    currency     char(3)     NOT NULL DEFAULT 'INR',
    no_overdraft boolean     NOT NULL DEFAULT false,
    created_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, code),
    UNIQUE (tenant_id, id)
);

CREATE TABLE journal_entries (
    id              bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id       uuid        NOT NULL REFERENCES tenants (id),
    idempotency_key text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 200),
    request_hash    text        NOT NULL,
    kind            text        NOT NULL,
    description     text        NOT NULL DEFAULT '',
    created_at      timestamptz NOT NULL DEFAULT now(),
    UNIQUE (tenant_id, idempotency_key),
    UNIQUE (tenant_id, id)
);

-- The composite foreign keys make it impossible for a posting to link one
-- company's entry to another company's account.
CREATE TABLE postings (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    tenant_id  uuid   NOT NULL,
    entry_id   bigint NOT NULL,
    account_id bigint NOT NULL,
    amount     bigint NOT NULL CHECK (amount <> 0),
    FOREIGN KEY (tenant_id, entry_id)   REFERENCES journal_entries (tenant_id, id),
    FOREIGN KEY (tenant_id, account_id) REFERENCES accounts (tenant_id, id)
);
CREATE INDEX postings_entry_idx   ON postings (entry_id);
CREATE INDEX postings_account_idx ON postings (tenant_id, account_id);

-- Cached balances, kept only for accounts that must never go negative.
-- Other accounts (fees, clearing) are summed on read, so that every payment
-- does not queue up behind a lock on the same fee-income row.
CREATE TABLE account_balances (
    account_id bigint PRIMARY KEY,
    tenant_id  uuid   NOT NULL,
    balance    bigint NOT NULL DEFAULT 0 CHECK (balance >= 0),
    FOREIGN KEY (tenant_id, account_id) REFERENCES accounts (tenant_id, id)
);

-- Balance in the account's natural direction: a wallet (liability) holding
-- money shows as positive, as does a bank account (asset).
CREATE VIEW account_statement WITH (security_invoker = true) AS
SELECT a.tenant_id,
       a.id AS account_id,
       a.code,
       a.type,
       a.currency,
       a.no_overdraft,
       COALESCE(SUM(p.amount), 0)
           * CASE WHEN a.type IN ('ASSET', 'EXPENSE') THEN 1 ELSE -1 END AS balance
FROM accounts a
LEFT JOIN postings p ON p.account_id = a.id
GROUP BY a.id;

-- Safety net: checked at COMMIT, after all lines of an entry are written.
CREATE FUNCTION assert_entry_balanced() RETURNS trigger
    LANGUAGE plpgsql
AS $$
DECLARE
    v_total numeric;
    v_lines integer;
BEGIN
    SELECT COALESCE(SUM(amount), 0), COUNT(*) INTO v_total, v_lines
    FROM postings WHERE entry_id = NEW.entry_id;

    IF v_total <> 0 OR v_lines < 2 THEN
        RAISE EXCEPTION 'journal entry % is not balanced', NEW.entry_id
            USING ERRCODE = 'LG002';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER postings_must_balance
    AFTER INSERT ON postings
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION assert_entry_balanced();

-- History is append-only. Mistakes are fixed with a reversing entry.
CREATE FUNCTION forbid_change() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION '% is append-only', TG_TABLE_NAME USING ERRCODE = 'LG003';
END $$;

CREATE TRIGGER journal_entries_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

CREATE TRIGGER postings_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON postings
    FOR EACH STATEMENT EXECUTE FUNCTION forbid_change();

-- Row-level security. FORCE applies it to the table owner too, which matters
-- because the SECURITY DEFINER functions below run as the owner.
ALTER TABLE tenants          ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenants          FORCE  ROW LEVEL SECURITY;
ALTER TABLE accounts         ENABLE ROW LEVEL SECURITY;
ALTER TABLE accounts         FORCE  ROW LEVEL SECURITY;
ALTER TABLE journal_entries  ENABLE ROW LEVEL SECURITY;
ALTER TABLE journal_entries  FORCE  ROW LEVEL SECURITY;
ALTER TABLE postings         ENABLE ROW LEVEL SECURITY;
ALTER TABLE postings         FORCE  ROW LEVEL SECURITY;
ALTER TABLE account_balances ENABLE ROW LEVEL SECURITY;
ALTER TABLE account_balances FORCE  ROW LEVEL SECURITY;

CREATE POLICY own_tenant ON tenants
    USING (id = app_tenant()) WITH CHECK (id = app_tenant());
CREATE POLICY own_tenant ON accounts
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON journal_entries
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON postings
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());
CREATE POLICY own_tenant ON account_balances
    USING (tenant_id = app_tenant()) WITH CHECK (tenant_id = app_tenant());

CREATE FUNCTION open_account(
    p_code         text,
    p_type         text,
    p_no_overdraft boolean DEFAULT false
) RETURNS bigint
    LANGUAGE plpgsql
    SECURITY DEFINER SET search_path = public, pg_temp
AS $$
DECLARE
    v_tenant uuid := app_tenant();
    v_id     bigint;
BEGIN
    IF v_tenant IS NULL THEN
        RAISE EXCEPTION 'no tenant selected' USING ERRCODE = 'LG004';
    END IF;

    INSERT INTO accounts (tenant_id, code, type, no_overdraft)
    VALUES (v_tenant, p_code, p_type, p_no_overdraft)
    ON CONFLICT (tenant_id, code) DO NOTHING
    RETURNING id INTO v_id;

    IF v_id IS NULL THEN
        -- Opening the same account again is fine if nothing about it differs.
        SELECT id INTO v_id FROM accounts
        WHERE tenant_id = v_tenant AND code = p_code
          AND type = p_type AND no_overdraft = p_no_overdraft;
        IF v_id IS NULL THEN
            RAISE EXCEPTION 'account % already exists with different settings', p_code
                USING ERRCODE = 'LG005';
        END IF;
    ELSIF p_no_overdraft THEN
        INSERT INTO account_balances (account_id, tenant_id) VALUES (v_id, v_tenant);
    END IF;

    RETURN v_id;
END $$;

-- Writes one balanced journal entry, atomically and at most once.
--
--   p_lines: [{"account": "wallet:alice", "amount": 500},
--             {"account": "merchant:shop", "amount": -500}]
--
-- Returns replayed = true when the key was already used for the same request.
-- If it raises, nothing is written and the key stays free for a retry.
-- Requires READ COMMITTED (the PostgreSQL default).
CREATE FUNCTION post_entry(
    p_key         text,
    p_kind        text,
    p_description text,
    p_lines       jsonb
) RETURNS TABLE (entry_id bigint, replayed boolean)
    LANGUAGE plpgsql
    SECURITY DEFINER SET search_path = public, pg_temp
AS $$
#variable_conflict use_column
DECLARE
    v_tenant uuid := app_tenant();
    v_hash   text;
    v_old    text;
    v_entry  bigint;
    v_count  integer;
    v_known  integer;
    v_total  numeric;
    r        record;
BEGIN
    IF v_tenant IS NULL THEN
        RAISE EXCEPTION 'no tenant selected' USING ERRCODE = 'LG004';
    END IF;

    IF p_lines IS NULL OR jsonb_typeof(p_lines) <> 'array' OR jsonb_array_length(p_lines) < 2 THEN
        RAISE EXCEPTION 'an entry needs at least two lines' USING ERRCODE = 'LG002';
    END IF;

    SELECT COUNT(*),
           COUNT(a.id),
           COALESCE(SUM((l.line ->> 'amount')::bigint), 0)
      INTO v_count, v_known, v_total
      FROM jsonb_array_elements(p_lines) AS l(line)
      LEFT JOIN accounts a ON a.tenant_id = v_tenant AND a.code = l.line ->> 'account';

    IF v_known <> v_count THEN
        RAISE EXCEPTION 'unknown account in entry' USING ERRCODE = 'LG006';
    END IF;
    IF v_total <> 0 THEN
        RAISE EXCEPTION 'entry does not balance: off by %', v_total USING ERRCODE = 'LG002';
    END IF;
    IF (SELECT COUNT(DISTINCT a.currency)
          FROM jsonb_array_elements(p_lines) AS l(line)
          JOIN accounts a ON a.tenant_id = v_tenant AND a.code = l.line ->> 'account') > 1 THEN
        RAISE EXCEPTION 'entry mixes currencies' USING ERRCODE = 'LG002';
    END IF;

    v_hash := encode(sha256(convert_to(
        jsonb_build_array(p_kind, p_description, p_lines)::text, 'UTF8')), 'hex');

    -- Claim the key first. A concurrent request with the same key waits here
    -- until this transaction ends, then sees the result.
    INSERT INTO journal_entries (tenant_id, idempotency_key, request_hash, kind, description)
    VALUES (v_tenant, p_key, v_hash, p_kind, p_description)
    ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
    RETURNING id INTO v_entry;

    IF v_entry IS NULL THEN
        SELECT id, request_hash INTO v_entry, v_old
          FROM journal_entries
         WHERE tenant_id = v_tenant AND idempotency_key = p_key;
        IF v_old <> v_hash THEN
            RAISE EXCEPTION 'idempotency key reused with a different request'
                USING ERRCODE = 'LG007';
        END IF;
        RETURN QUERY SELECT v_entry, true;
        RETURN;
    END IF;

    INSERT INTO postings (tenant_id, entry_id, account_id, amount)
    SELECT v_tenant, v_entry, a.id, (l.line ->> 'amount')::bigint
      FROM jsonb_array_elements(p_lines) AS l(line)
      JOIN accounts a ON a.tenant_id = v_tenant AND a.code = l.line ->> 'account';

    -- Move guarded balances in account-id order so two entries touching the
    -- same accounts cannot deadlock. The UPDATE takes the row lock, and its
    -- WHERE clause is re-checked after any wait, so overdrafts cannot slip in.
    FOR r IN
        SELECT a.id,
               a.code,
               SUM((l.line ->> 'amount')::bigint)
                   * CASE WHEN a.type IN ('ASSET', 'EXPENSE') THEN 1 ELSE -1 END AS delta
          FROM jsonb_array_elements(p_lines) AS l(line)
          JOIN accounts a ON a.tenant_id = v_tenant AND a.code = l.line ->> 'account'
         WHERE a.no_overdraft
         GROUP BY a.id
         ORDER BY a.id
    LOOP
        UPDATE account_balances
           SET balance = balance + r.delta
         WHERE account_id = r.id AND balance + r.delta >= 0;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'insufficient funds in %', r.code USING ERRCODE = 'LG001';
        END IF;
    END LOOP;

    RETURN QUERY SELECT v_entry, false;
END $$;

REVOKE ALL ON FUNCTION open_account(text, text, boolean) FROM PUBLIC;
REVOKE ALL ON FUNCTION post_entry(text, text, text, jsonb) FROM PUBLIC;

GRANT SELECT ON tenants, accounts, journal_entries, postings, account_balances, account_statement TO ledger_app;
GRANT INSERT (id, name) ON tenants TO ledger_app;
GRANT EXECUTE ON FUNCTION open_account(text, text, boolean) TO ledger_app;
GRANT EXECUTE ON FUNCTION post_entry(text, text, text, jsonb) TO ledger_app;
