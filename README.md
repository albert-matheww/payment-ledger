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
- Refunds reserve the money first, return the fee in proportion, and stay
  pending until the gateway answers.
- A payout takes a merchant's whole balance, only from money that has reached
  the bank; two at once cannot both succeed.
- Reconciliation books a settlement report, payments less refunds, only when
  every line matches.
- A Razorpay adapter, for test keys only. It refuses to start with a live key.

## API

| Endpoint | Purpose |
| --- | --- |
| `POST /admin/tenants` | Add a company (`X-Admin-Key`). Returns its API key once |
| `POST /v1/payments` | Create a payment (`Idempotency-Key`) |
| `GET /v1/payments/{id}` | State and ledger lines |
| `POST /v1/payments/{id}/checkout-result` | The browser's reply after Razorpay checkout |
| `POST /v1/payments/{id}/refunds` | Full or partial refund (`Idempotency-Key`) |
| `POST /v1/payouts` | Pay a merchant its balance (`Idempotency-Key`) |
| `POST /v1/payouts/{id}/simulate` | Test only: the bank accepts or rejects it |
| `POST /v1/reconciliation` | Check a settlement report against the ledger |
| `GET /v1/mock-report` | Test only: the mock gateway's settlement report |
| `GET /v1/payments`, `/v1/refunds`, `/v1/payouts`, `/v1/entries` | Recent records |
| `GET /v1/accounts` | Account balances |
| `POST /hooks/{gateway}/{tenant}` | Gateway webhooks, signed per company |
| `POST /mock-gateway/orders/{ref}/pay` | Test only: pay an order in a chosen way |
| `POST /mock-gateway/refunds/{ref}/settle` | Test only: finish or fail a refund |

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

## Razorpay test mode

1. Set `RAZORPAY_KEY_ID` and `RAZORPAY_KEY_SECRET` to your **test** keys in the
   environment. Never commit them.
2. Add a company with `{"name": "...", "gateway": "razorpay"}`.
3. In the Razorpay dashboard, add a webhook for `payment.captured` and
   `payment.failed` to `https://<your-host>/hooks/razorpay/<tenantId>`, using the
   `webhookSecret` returned in step 2. Payment capture must be set to automatic.

The adapter is tested against a local stand-in for Razorpay's API, not yet
against Razorpay itself.

## Dashboard

A React screen for trying every flow, with the trial balance always in view.
With the server running:

```bash
cd dashboard
npm ci
npm run dev
```

Then open http://localhost:5173 and create a company with your admin key.

## Tests

```sh
# Database rules: 28 checks, including 1,000 concurrent debits
PGHOST=localhost PGUSER=postgres ./database/test.sh

# API end to end, against the database prepared above
mvn -f backend/pom.xml verify
```

GitHub Actions runs both on every push.

## Next

- [ ] Docker setup and demo script

[How the ledger works](docs/how-the-ledger-works.md)
