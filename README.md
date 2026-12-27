# payment-ledger

A multi-company double-entry payment ledger, built to run against payment gateway
**test mode**. It does not handle real money.

## What works today

The ledger core, in PostgreSQL:

- **Atomic:** an entry is written completely or not at all.
- **At most once:** repeating a request with the same idempotency key changes nothing.
- **No overdrafts:** enforced under concurrent load by row locks and a check.
- **Isolated:** row-level security keeps each company to its own data.
- **Append-only:** history cannot be edited or deleted.

The application role cannot write to ledger tables directly; it goes through
`post_entry()`.

## Run the tests

Needs PostgreSQL 16 or newer with `psql` and `pgbench`, and a superuser login.

```sh
PGHOST=localhost PGUSER=postgres PGPASSWORD=... ./database/test.sh
```

The script creates a throwaway database, runs 28 checks (including 1,000
concurrent debits and a connection killed mid-payment) and drops the database.

## Next

- [ ] Payments API in Java and Spring Boot, mock gateway, webhooks
- [ ] Razorpay test-mode adapter
- [ ] Refunds, settlement and reconciliation
- [ ] React dashboard
- [ ] Docker setup and demo script

[How the ledger works](docs/how-the-ledger-works.md)
