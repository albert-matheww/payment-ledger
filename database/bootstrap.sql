-- Run once per database, as a superuser, before the migrations.
--   ledger_owner : owns the tables and runs migrations
--   ledger_app   : what the application acts as; no direct writes to the ledger
-- Neither is a superuser, so row-level security applies to both.
DO $$ BEGIN CREATE ROLE ledger_owner NOLOGIN NOSUPERUSER NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

DO $$ BEGIN CREATE ROLE ledger_app NOLOGIN NOSUPERUSER NOBYPASSRLS;
EXCEPTION WHEN duplicate_object THEN NULL; END $$;

GRANT ALL ON SCHEMA public TO ledger_owner;
GRANT USAGE ON SCHEMA public TO ledger_app;
