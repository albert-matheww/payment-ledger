-- Gateways take refunds out of what they settle, so a settlement report
-- carries refunds too, and each one must be settled only once.
ALTER TABLE refunds ADD COLUMN settled_report text;
GRANT UPDATE (settled_report) ON refunds TO ledger_app;
