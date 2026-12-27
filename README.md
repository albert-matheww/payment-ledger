# payment-ledger

![CI](https://github.com/albert-matheww/payment-ledger/actions/workflows/ci.yml/badge.svg)

A multi-company double-entry ledger for payments that stays correct when things
fail: the server dies, a webhook is lost or arrives three times, two requests
race for the same money. Java 21, Spring Boot, PostgreSQL and React.

It runs against a mock gateway or Razorpay **test mode**. It does not handle
real money.

![The dashboard, with payments on the left and the trial balance on the right](docs/dashboard.png)

*The dashboard, shown with sample data.*

## Try it

Needs Docker and Python 3.

```sh
python3 scripts/make_env.py      # writes .env with random secrets
docker compose up -d --build
```

Open http://localhost:8080 and create a company with the `APP_ADMIN_KEY` from
`.env`. Then:

1. Create a payment and choose **Pays, but the webhook is lost**. The books do
   not move until the sweeper asks the gateway, about a minute later.
2. Refund part of a payment, then finish or fail it under **Refunds**.
3. Under **Payouts**, try to pay the merchant. It is refused until the money has
   reached the bank.
4. Under **Settlement**, change one amount and watch the report get blocked. Put
   it back, book it, and pay out.

## Kill the server mid-payment

```sh
python3 scripts/chaos_demo.py
```

It creates 100 payments, kills the server with `SIGKILL` while customers are
paying, restarts it and retries. From one run in GitHub Actions:

```
1. Created 100 payments of Rs 100.
2. Customers are paying. Killing the server with SIGKILL now.
   36 customers heard back, 64 did not.
3. Restarted. 36 payments are in the books, every one complete.
4. The others press Pay again, and every order is sent again with its old key.
PASSED: 100 payments, each posted exactly once. The books balance.
```

The numbers in steps 2 and 3 differ from run to run. The last line must not.

## How it works

```mermaid
flowchart LR
    UI[Dashboard or API client] -->|API key, Idempotency-Key| API[Spring Boot]
    API -->|create order| GW[Gateway: mock or Razorpay test]
    GW -->|signed webhook| IN[(Webhook inbox)]
    IN --> W[Worker]
    S[Sweeper] -->|what happened?| GW
    W --> L[(post_entry in PostgreSQL)]
    S --> L
    API --> L
```

| Problem | What handles it |
| --- | --- |
| Crash halfway through | The entry and the status change share one database transaction |
| Client retries | Idempotency key with a hash of the request, unique per company |
| Webhook sent twice | Stored once per event id, and each movement has its own ledger key |
| Webhook lost | A sweeper asks the gateway about anything still unanswered |
| Late failure after success | The payment's state machine ignores it |
| Two debits race for the last rupee | A conditional `UPDATE` that locks the balance row |
| Forgotten `WHERE company = ?` | Row-level security, forced even on the table owner |
| A bug tries to rewrite history | Triggers reject `UPDATE` and `DELETE` on entries |

The application cannot write to the ledger tables at all. It calls
`post_entry()`, which refuses an entry that does not sum to zero.

Calls to the gateway are never made inside a database transaction, because they
cannot be rolled back. The intent is committed first; if the answer is lost, the
same call is made again or the sweeper asks.

[How the ledger works](docs/how-the-ledger-works.md) goes through the design and
its limits.

### The money, account by account

| Step | Debit | Credit |
| --- | --- | --- |
| Customer pays | Held by the gateway | Owed to merchant, our fees |
| Refund requested | Owed to merchant, our fees | Refunds on the way |
| Refund done | Refunds on the way | Held by the gateway |
| Settlement booked | In the bank | Held by the gateway |
| Payout created | Owed to merchant | Payouts on the way |
| Payout done | Payouts on the way | In the bank |

## API

| Endpoint | Purpose |
| --- | --- |
| `POST /admin/tenants` | Add a company (`X-Admin-Key`). Returns its API key once |
| `POST /v1/payments` | Create a payment (`Idempotency-Key`) |
| `GET /v1/payments/{id}` | State and ledger lines |
| `POST /v1/payments/{id}/checkout-result` | The browser's reply after Razorpay checkout |
| `POST /v1/payments/{id}/refunds` | Full or partial refund (`Idempotency-Key`) |
| `POST /v1/payouts` | Pay a merchant its balance (`Idempotency-Key`) |
| `POST /v1/reconciliation` | Check a settlement report against the ledger |
| `GET /v1/payments`, `/v1/refunds`, `/v1/payouts`, `/v1/entries` | Recent records |
| `GET /v1/accounts` | Account balances |
| `POST /hooks/{gateway}/{tenant}` | Gateway webhooks, signed per company |
| `POST /mock-gateway/orders/{ref}/pay` | Test only: the customer pays, in a chosen way |
| `POST /mock-gateway/refunds/{ref}/settle` | Test only: the gateway finishes or fails a refund |
| `POST /v1/payouts/{id}/simulate` | Test only: the bank accepts or rejects a payout |
| `GET /v1/mock-report` | Test only: the mock gateway's settlement report |

`/v1` calls need `Authorization: Bearer <api key>`.

Amounts are whole numbers of paise: a fraction, or a number sent as text, is
refused and never rounded. A refund is at least ₹1 and may not leave less than
₹1 behind. Every refusal looks the same:
`{"error": "exceeds_payment", "message": "Only ₹5.00 of this payment is left to refund"}`.

## Tests

| What | Where |
| --- | --- |
| 28 database checks, including 1,000 debits from 50 clients | `database/test.sh` |
| 36 Java tests against a real PostgreSQL | `backend/src/test` |
| Money parsing on the dashboard | `dashboard/src/lib/money.test.ts` |
| A browser following money from payment to payout | `dashboard/e2e` |
| Killing the server or the database mid-payment | `scripts/chaos_demo.py` |
| 55 bad or unusual requests | `scripts/probe.py` |
| 100 sessions of random operations, with the books added up again outside the database | `scripts/fuzz.py` |

GitHub Actions runs them on every push, except the random sessions. The
**Stress** workflow, started by hand from the Actions tab, runs those too, and
runs the Java tests, the browser test and the kill demo 100 times each.

## Working on it

Needs Java 21, Maven, Node 22 and PostgreSQL 16 or newer. On an empty database,
as a superuser:

```sh
createdb ledger
psql -d ledger -f database/bootstrap.sql -f database/logins.sql
# give ledger_api and ledger_migrator passwords, then:
DB_PASSWORD=... DB_MIGRATION_PASSWORD=... APP_ADMIN_KEY=... \
    mvn -f backend/pom.xml spring-boot:run
```

In a second terminal, `cd dashboard && npm ci && npm run dev`, then open
http://localhost:5173.

## Razorpay test mode

1. Put your **test** keys in `.env` as `RAZORPAY_KEY_ID` and
   `RAZORPAY_KEY_SECRET`. Never commit them.
2. Create a company with `{"name": "...", "gateway": "razorpay"}`.
3. In the Razorpay dashboard, add a webhook for `payment.captured`,
   `payment.failed`, `refund.processed` and `refund.failed` to
   `https://<your-host>/hooks/razorpay/<tenantId>`, using the `webhookSecret`
   from step 2. Set payment capture to automatic.

Live keys are refused at startup. The adapter is tested against a local stand-in
for Razorpay's API, **not yet against Razorpay itself**.

## Not built

- User logins and roles. A company has one API key.
- Maker-checker approval, wallets, recurring payments and disputes.
- A real bank: payouts are accepted or rejected by hand.
- A screen for webhooks that could not be applied. They are kept in
  `webhook_inbox`, marked `NEEDS_REVIEW`.
- Importing Razorpay settlement reports, and the gateway's own fees on them.
- Rate limiting, pagination (lists show the newest records only) and encryption
  of stored webhook secrets.
- A public deployment. Turn the mock gateway off (`app.mock-gateway=false`)
  before anyone else can reach it, since it lets the caller play the customer.
