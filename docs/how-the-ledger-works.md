# How the ledger works

Read this with `backend/src/main/resources/db/migration/V1__ledger_core.sql` open.

## The model

A **journal entry** is one money movement. It has two or more **postings**, each
against an **account**. Amounts are whole paise; positive is a debit, negative a
credit, and each entry sums to zero.

A customer paying a merchant 1.00 rupee, with a 2 paise fee:

| Account | Amount | Meaning |
| --- | --- | --- |
| gateway:clearing | +100 | the gateway owes us |
| merchant:shop | -98 | we owe the shop |
| income:fees | -2 | our income |

## Why one database function

`post_entry()` runs inside the caller's transaction. The service posts the entry
and updates the payment, and both commit together or neither does.

The app role has no INSERT, UPDATE or DELETE on ledger tables, so no code path in
the service can skip the checks.

## Questions worth being able to answer

**The server dies halfway through a payment. What happens?**
The transaction never commits, so PostgreSQL discards all of it. The test kills
the connection to show this.

**Two requests arrive with the same idempotency key at once.**
Both try to insert the key. The unique constraint makes the second wait for the
first. If the first commits, the second inserts nothing and returns the existing
entry. If the first rolls back, the second goes ahead.

**Two debits race for the last rupee.**
`UPDATE ... SET balance = balance + delta WHERE balance + delta >= 0` locks the
row. The second waits, then re-checks the condition against the new balance and
matches no row.

**Why not SERIALIZABLE isolation?**
It would also be correct, but callers would have to retry aborted transactions.
Row locks on only the accounts that need them make conflicting requests wait
instead.

**Why do fee accounts have no cached balance?**
Every payment touches them. A locked balance row there would make all payments of
a company queue behind each other. They are summed from postings when read.

**Why is the gateway never called inside a database transaction?**
A rollback cannot take back a request another company has already received. So
the payment or refund is committed first and the gateway is called after. If the
answer is lost, it stays pending and the same call is made again with the same
identifier, or the sweeper asks what happened.

**The same webhook arrives three times, once under a new event id.**
The inbox stores each event id once. The new id gets in, but the payment is
already successful and the ledger key `payment:<id>` has been used, so nothing
is posted again.

**Why can't two payouts spend the same settled money?**
Payouts of one company take turns on an advisory lock while they compare the
merchant's balance with what is in the bank and not already on its way out.

**What stops deadlocks?**
Balance rows are always updated in account-id order.

**What stops one company reading another's data?**
Row-level security, forced even on the table owner. The company is set per
transaction in `app.tenant_id`; when it is unset, no rows match.

**What are the limits of this design?**
- The service is trusted to set the right `app.tenant_id`. Row-level security
  protects against forgotten filters, not against a fully compromised service.
- Summing postings for unguarded accounts gets slower as history grows. Periodic
  balance snapshots would fix that.
- It needs READ COMMITTED isolation.
- Settlement reports do not model the gateway's own fees.
