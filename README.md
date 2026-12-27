# payment-ledger

![CI](https://github.com/albert-matheww/payment-ledger/actions/workflows/ci.yml/badge.svg)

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

The payments API, in Java 21 and Spring Boot:

- One API key per company, and an `Idempotency-Key` on every new payment.
- The payment is committed before the gateway is called, never during.
- Webhooks are verified, stored once and applied later by a worker.
- A sweeper asks the gateway about payments it has heard nothing about.
- A mock gateway can decline, lose, repeat or reorder its webhooks.

## API

| Endpoint | Purpose |
| --- | --- |
| `POST /admin/tenants` | Add a company (`X-Admin-Key`). Returns its API key once |
| `POST /v1/payments` | Create a payment (`Idempotency-Key`) |
| `GET /v1/payments/{id}` | State and ledger lines |
| `GET /v1/accounts` | Account balances |
| `POST /hooks/{gateway}/{tenant}` | Gateway webhooks, signed per company |
| `POST /mock-gateway/orders/{ref}/pay` | Test only: pay an order in a chosen way |

Amounts are in paise. `/v1` calls need `Authorization: Bearer <api key>`.

## Run it

Needs Java 21, Maven and PostgreSQL 16 or newer. On an empty database, as a
superuser:

```sh
createdb ledger
psql -d ledger -f database/bootstrap.sql -f database/logins.sql
# give ledger_api and ledger_migrator passwords, then:
DB_PASSWORD=... DB_MIGRATION_PASSWORD=... APP_ADMIN_KEY=... \
    mvn -f backend/pom.xml spring-boot:run
```

## Tests

```sh
# Database rules: 28 checks, including 1,000 concurrent debits
PGHOST=localhost PGUSER=postgres ./database/test.sh

# API end to end, against the database prepared above
mvn -f backend/pom.xml verify
```

GitHub Actions runs both on every push.

## Next

- [ ] Razorpay test-mode adapter
- [ ] Refunds, settlement and reconciliation
- [ ] React dashboard
- [ ] Docker setup and demo script

[How the ledger works](docs/how-the-ledger-works.md)
