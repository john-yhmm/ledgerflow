# 0013. Book unmatched captures to a suspense account, once per capture

Status: accepted, 2026-12-17. Adds a lock to the order in [0008](0008-use-read-committed-with-explicit-row-locks.md).

## Context

The provider reports captures that fit no payment we know: another amount, a second charge, a payment nobody registered. The provider holds the money, but the books did not show it. The trial balance cannot reveal that, because nothing is missing on only one side.

## Decision

Such a capture is booked as 1100 debit, 2900 credit, in the transaction that quarantines its event.

- **The unit is the capture, not the webhook.** `payments.unmatched_capture` has one row for each capture, with a unique key on provider, payment id, time, amount and currency. Its id is the `source_id` of the entry.
- **The same capture always has the same time.** This comes from the webhook contract. Only a missing time is matched by payment and amount alone. An impossible time is other money.
- **Matching releases the money.** When the capture is applied, the suspense entry is reversed and the normal capture entry is posted, in one transaction and on the same day.
- **An advisory lock on provider and payment id** comes before the lock on the payment. While a payment is not registered, there is no row to lock. The order is: event, reports about the payment, payment, journal.
- **An operator can accept another amount** than the registered one. The payment stores both amounts, and the registered one never changes.

## Alternatives rejected

- **One entry per webhook.** The same money would be booked several times, and every entry would balance.
- **Move it directly with 2900 debit, 2100 credit.** One entry less, but a payment would then have two possible forms of capture entry, and a correction ([0012](0012-number-the-entries-of-a-fact.md)) would take one of them for a mistake.
- **Let an operator change the registered amount.** It is what a report is checked against. If it can change, any amount can be made to fit.
- **A job that books quarantined events later.** Leaves a gap in which the money is in neither place.
- **SERIALIZABLE in place of the advisory lock.** Finds the race too, but then every transaction must be able to run again.

## Consequences

- When in doubt, too much is in suspense and not too little. One capture reported with and without a time counts twice until it is matched.
- A capture from suspense counts on the day of its release and not on its own day. Otherwise the provider would owe us the money twice for the days in between.
- PostgreSQL does not enforce the advisory lock. New code that books or releases has to take it.
- Other currencies are not booked, because the ledger has only THB accounts. They stay in the operator's list.
- Whoever holds the webhook secret can create entries on 1100 and 2900. They never reach 2100 without a payment.
- Money that belongs to no payment stays in suspense until LF-025.
