-- Logins for development and CI. Run after bootstrap.sql, as a superuser.
-- These have no password, which only works on a throwaway database that trusts
-- local connections. Anywhere else, give each one a password.
CREATE ROLE ledger_api LOGIN;
CREATE ROLE ledger_migrator LOGIN;
GRANT ledger_app TO ledger_api;
GRANT ledger_owner TO ledger_migrator;
-- Migrations create tables as ledger_owner.
ALTER ROLE ledger_migrator SET role = 'ledger_owner';
