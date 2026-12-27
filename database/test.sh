#!/usr/bin/env bash
# Tests the ledger against a real PostgreSQL server.
# Needs psql, createdb, dropdb, pgbench and a superuser connection, taken from the
# usual PGHOST / PGPORT / PGUSER / PGPASSWORD variables.
set -euo pipefail

cd "$(dirname "$0")/.."
export PGDATABASE="ledger_test_$$"
createdb "$PGDATABASE"
WORK="$(mktemp -d)"
trap 'dropdb --force "$PGDATABASE"; rm -rf "$WORK"' EXIT

admin() { psql -X -q -v ON_ERROR_STOP=1 -At "$@"; }

admin -f database/bootstrap.sql
PGOPTIONS="-c role=ledger_owner" admin -f backend/src/main/resources/db/migration/V1__ledger_core.sql

A=11111111-1111-1111-1111-111111111111
B=22222222-2222-2222-2222-222222222222

# Run SQL as the application role, acting for one company.
as_tenant() { PGOPTIONS="-c role=ledger_app -c app.tenant_id=$1" admin -c "$2"; }

PASSED=0
pass() { PASSED=$((PASSED + 1)); echo "  ok   $1"; }
fail() { echo "  FAIL $1"; exit 1; }
expect() { # description, expected, actual
    [[ "$2" == "$3" ]] && pass "$1" || fail "$1 (expected '$2', got '$3')"
}
expect_error() { # description, tenant, SQL, text the error must contain
    local out
    if out="$(as_tenant "$2" "$3" 2>&1)"; then fail "$1 (no error)"; fi
    [[ "$out" == *"$4"* ]] && pass "$1" || fail "$1 (got: $out)"
}

entries() { as_tenant "$A" "SELECT count(*) FROM journal_entries"; }
balance() { as_tenant "$1" "SELECT balance::bigint FROM account_statement WHERE code = '$2'"; }

for T in "$A" "$B"; do
    as_tenant "$T" "INSERT INTO tenants (id, name) VALUES ('$T', 'Company ${T:0:1}')"
    as_tenant "$T" "SELECT open_account('gateway', 'ASSET');
                    SELECT open_account('wallet:alice', 'LIABILITY', true);
                    SELECT open_account('merchant:shop', 'LIABILITY', true);
                    SELECT open_account('fees', 'INCOME')" >/dev/null
done

TOPUP="SELECT replayed FROM post_entry('topup-1', 'TOPUP', 'Alice adds money',
       '[{\"account\":\"gateway\",\"amount\":50000},{\"account\":\"wallet:alice\",\"amount\":-50000}]')"

echo "Posting"
expect "a balanced entry is accepted"            "f"     "$(as_tenant $A "$TOPUP")"
expect "the wallet shows the money"              "50000" "$(balance $A wallet:alice)"
expect "the same request again is a replay"      "t"     "$(as_tenant $A "$TOPUP")"
expect "a replay adds no money"                  "50000" "$(balance $A wallet:alice)"
expect_error "a reused key with new content is refused" $A \
    "SELECT post_entry('topup-1','TOPUP','Alice adds money','[{\"account\":\"gateway\",\"amount\":1},{\"account\":\"wallet:alice\",\"amount\":-1}]')" \
    "idempotency key reused"
expect_error "an unbalanced entry is refused" $A \
    "SELECT post_entry('bad-1','X','','[{\"account\":\"gateway\",\"amount\":100},{\"account\":\"fees\",\"amount\":-99}]')" \
    "does not balance"
expect_error "a fractional paisa is refused" $A \
    "SELECT post_entry('bad-2','X','','[{\"account\":\"gateway\",\"amount\":0.5},{\"account\":\"fees\",\"amount\":-0.5}]')" \
    "invalid input syntax"

BEFORE="$(entries)"
expect_error "an overdraft is refused" $A \
    "SELECT post_entry('big','BUY','','[{\"account\":\"wallet:alice\",\"amount\":50001},{\"account\":\"merchant:shop\",\"amount\":-50001}]')" \
    "insufficient funds"
expect "a refused entry leaves nothing behind" "$BEFORE" "$(entries)"

echo "Company isolation"
expect "company B sees none of A's entries"   "0" "$(as_tenant $B 'SELECT count(*) FROM journal_entries')"
expect "company B's same-named wallet is empty" "0" "$(balance $B wallet:alice)"
expect "with no company selected, nothing is visible" "0" \
    "$(PGOPTIONS='-c role=ledger_app' admin -c 'SELECT count(*) FROM accounts')"
expect_error "with no company selected, posting is refused" "" \
    "SELECT post_entry('x','X','','[{\"account\":\"gateway\",\"amount\":1},{\"account\":\"fees\",\"amount\":-1}]')" \
    "no tenant selected"
as_tenant $B "SELECT open_account('wallet:bob', 'LIABILITY', true)" >/dev/null
expect_error "company A cannot post to B's account" $A \
    "SELECT post_entry('x2','X','','[{\"account\":\"gateway\",\"amount\":1},{\"account\":\"wallet:bob\",\"amount\":-1}]')" \
    "unknown account"

echo "The application cannot bypass the rules"
expect_error "no direct insert into postings" $A \
    "INSERT INTO postings (tenant_id, entry_id, account_id, amount) VALUES ('$A', 1, 1, 5)" "permission denied"
expect_error "no editing a cached balance" $A \
    "UPDATE account_balances SET balance = 999999" "permission denied"
expect_error "no deleting history" $A "DELETE FROM postings" "permission denied"
if PGOPTIONS="-c role=ledger_owner -c app.tenant_id=$A" admin -c "UPDATE postings SET amount = 1" >/dev/null 2>&1; then
    fail "even the table owner cannot edit history"
else
    pass "even the table owner cannot edit history"
fi

echo "A crash before COMMIT"
BEFORE="$(entries)"
PGAPPNAME=crash_test as_tenant $A "BEGIN;
    SELECT post_entry('crash-1','BUY','','[{\"account\":\"wallet:alice\",\"amount\":100},{\"account\":\"merchant:shop\",\"amount\":-100}]');
    SELECT pg_sleep(30);
    COMMIT" >"$WORK/crash.log" 2>&1 &
CRASH_PID=$!
KILLED=0
for _ in $(seq 100); do
    KILLED="$(admin -c "SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity
                        WHERE application_name = 'crash_test' AND wait_event = 'PgSleep'")"
    [[ "$KILLED" == 1 ]] && break
    sleep 0.1
done
wait "$CRASH_PID" || true
expect "the connection was killed mid-payment" "1"       "$KILLED"
expect "the half-done entry was rolled back"   "$BEFORE" "$(entries)"
expect "the wallet is untouched"               "50000"   "$(balance $A wallet:alice)"

echo "Concurrency"
# Test helper: true if the debit was made, false if the wallet had too little.
admin <<'SQL'
CREATE FUNCTION test_try_debit() RETURNS boolean LANGUAGE plpgsql AS $$
BEGIN
    PERFORM post_entry(gen_random_uuid()::text, 'BUY', '',
        '[{"account":"wallet:alice","amount":100},
          {"account":"merchant:shop","amount":-98},
          {"account":"fees","amount":-2}]');
    RETURN true;
EXCEPTION WHEN SQLSTATE 'LG001' THEN
    RETURN false;
END $$;
SQL
# 1,000 debits of 100 paise from a wallet holding 50,000: exactly 500 can succeed.
echo "SELECT test_try_debit();" > "$WORK/debit.sql"
PGOPTIONS="-c role=ledger_app -c app.tenant_id=$A" \
    pgbench -n -c 50 -j 4 -t 20 -f "$WORK/debit.sql" "$PGDATABASE" >"$WORK/bench.log" 2>&1 \
    || { cat "$WORK/bench.log"; fail "pgbench run"; }
expect "exactly 500 of 1,000 debits succeed" "500" \
    "$(as_tenant $A "SELECT count(*) FROM journal_entries WHERE kind = 'BUY'")"
expect "the wallet ends at zero, not below" "0"     "$(balance $A wallet:alice)"
expect "the merchant is owed 500 x 98"      "49000" "$(balance $A merchant:shop)"
expect "fees are 500 x 2"                   "1000"  "$(balance $A fees)"

# 50 clients send the very same request at once.
cat > "$WORK/same.sql" <<'SQL'
SELECT post_entry('same-key', 'TOPUP', '',
    '[{"account":"gateway","amount":700},{"account":"wallet:alice","amount":-700}]');
SQL
PGOPTIONS="-c role=ledger_app -c app.tenant_id=$A" \
    pgbench -n -c 50 -j 4 -t 1 -f "$WORK/same.sql" "$PGDATABASE" >"$WORK/bench.log" 2>&1 \
    || { cat "$WORK/bench.log"; fail "pgbench run"; }
expect "50 identical requests add the money once" "700" "$(balance $A wallet:alice)"

echo "Books"
expect "all postings sum to zero" "0" "$(admin -c 'SELECT sum(amount) FROM postings')"
expect "cached balances match the postings" "0" "$(admin -c "
    SELECT count(*) FROM account_balances b
    JOIN account_statement s ON s.account_id = b.account_id
    WHERE b.balance <> s.balance")"

echo "All $PASSED checks passed."
