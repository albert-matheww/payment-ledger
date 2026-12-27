#!/bin/sh
# Runs once, when the database volume is first created.
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" -f /schema/bootstrap.sql

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -v api="$API_DB_PASSWORD" -v migrator="$MIGRATOR_DB_PASSWORD" <<'SQL'
CREATE ROLE ledger_api LOGIN PASSWORD :'api';
CREATE ROLE ledger_migrator LOGIN PASSWORD :'migrator';
GRANT ledger_app TO ledger_api;
GRANT ledger_owner TO ledger_migrator;
-- Migrations create tables as ledger_owner.
ALTER ROLE ledger_migrator SET role = 'ledger_owner';
SQL
