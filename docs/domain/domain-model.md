# Domain model

## Objects

```mermaid
erDiagram
    ORDER ||--|| PAYMENT : "is paid by"
    ORDER ||--|{ ORDER_ITEM : has
    SELLER ||--o{ ORDER_ITEM : sells
    PAYMENT ||--o{ PROVIDER_EVENT : "is reported on by"
    PAYMENT ||--o{ JOURNAL_ENTRY : "is captured as"
    JOURNAL_ENTRY ||--|{ JOURNAL_LINE : has
    LEDGER_ACCOUNT ||--o{ JOURNAL_LINE : "is moved by"
    PAYMENT ||--o| OUTBOX_EVENT : "is announced by"
    PROVIDER_EVENT }o--o| UNMATCHED_CAPTURE : "reports"
    UNMATCHED_CAPTURE ||--|{ JOURNAL_ENTRY : "is in suspense as"
```

- **Seller**: a business that sells through the marketplace. Only a name for now; it cannot log in.
- **Order**: what a customer bought, under the merchant's reference. It has 1 to 100 items, possibly from several sellers, and exactly one payment for its total. It never changes; changes after payment will be refunds.
- **Order item**: one line of an order: seller, description, quantity, unit price, and their product.
- **Payment**: what we expect, its current state, and what was really captured. The expected amount and currency never change after registration. The captured amount is set once.
- **Provider event**: evidence. The stored bytes and signature never change; only the processing columns do.
- **Journal entry**: the financial truth. Nothing about it ever changes. A wrong one is reversed and posted again, so a payment can have several, of which one is current. A suspense entry is reversed when its money is matched.
- **Unmatched capture**: money the provider reported and that we could not match. One for each capture, however many events report it. It is in suspense until it is released.
- **Outbox event**: an obligation to tell the merchant.

The lines in the diagram are relationships between ideas. Between modules they are not foreign keys, with one exception: an order names its payment. See [schema.md](../database/schema.md).

A payment can exist without an order, when it is registered on its own. Such a payment is captured as usual, but fulfilment (LF-014) cannot split it among sellers.

## Payment lifecycle

| Event | PENDING | AUTHORIZED | FAILED | CAPTURED |
|---|---|---|---|---|
| authorized | AUTHORIZED | ignore | ignore | ignore |
| failed | FAILED | FAILED | ignore | ignore, count it |
| captured, amount as registered | CAPTURED + post | CAPTURED + post | CAPTURED + post | same time: ignore; other time: quarantine |
| captured, other amount or currency | quarantine | quarantine | quarantine | quarantine |
| an operator accepts the other amount | CAPTURED + post | CAPTURED + post | CAPTURED + post | refuse |

In the column CAPTURED, reports are compared with the captured amount and no longer with the registered one. Quarantine also means: book the money to suspense.

The states have a rank: PENDING, AUTHORIZED, FAILED, CAPTURED. An event can only move a payment to a higher rank. The final state is therefore the highest rank ever reported, and taking a maximum does not depend on order or on repetition. That is why duplicates and reordering are harmless.

**A capture at another time is not a repetition.** The same capture reported twice carries the same time, even under another webhook id. Another time means that the provider may have charged the customer twice. The first capture that we process is posted, and the other one goes to quarantine as `SECOND_CAPTURE` and its money to suspense. The status still does not depend on the order. Which of the two times is in the books does, and that is why a person is told.

**Assumption:** `failed` describes one attempt and is not final. A customer whose card is declined may try again on the same provider payment. Stripe PaymentIntents work this way. If the provider reports a capture, we record it even after a failure, because the money exists.

**Consequence to know about:** after `failed`, a new `authorized` is ignored, so the payment shows FAILED until the capture arrives. The final state is right; the state in between can look pessimistic.

## Provider event lifecycle

| Status | Meaning | Next |
|---|---|---|
| RECEIVED | Stored, waiting or being retried | any of the others |
| PROCESSED | Changed the payment | final |
| IGNORED | Valid, but nothing to do: duplicate, outdated, or a type we do not handle and that carries no amount | final |
| QUARANTINED | Contradicts what we know, cannot be read, or ran out of attempts | RECEIVED, by operator requeue; PROCESSED, if an operator accepts its amount; CLOSED, by an operator |
| CLOSED | An operator decided that it will never be processed. Keeps the reason and time of its quarantine. | final, checked by triggers |

## Invariants

| # | Rule | Enforced by |
|---|---|---|
| I1 | Every journal entry has debits = credits = its total, and the total is above zero | Database trigger and check constraints |
| I2 | Journal rows are never updated or deleted | Database triggers and privileges |
| I3 | A payment is CAPTURED exactly when it has one current capture entry for the captured amount | One transaction, payment row lock, unique constraint. A reversal without a new posting is prevented only by the application. |
| I4 | A CAPTURED payment has exactly one `payment.captured` outbox event | Same transaction, unique constraint |
| I5 | A webhook answered with 200 is stored | Commit before response |
| I6 | The expected amount and currency of a payment never change | Column privileges, no update mapping |
| I7 | Every operator change has an audit row | Same transaction |
| I8 | A fact has at most one posting that is not reversed, and a reversal is an exact mirror | Unique key, foreign key to the previous revision, database trigger |
| I9 | What was captured is decided once, and so is a release from suspense | Triggers |
| I10 | Captured money is in suspense or with its payment, never in both. It leaves suspense only with its payment, or when an operator closes the last open event about it. | Advisory lock, one transaction, unique key |
| I11 | Money in suspense has an open event that asks about it | Advisory lock, the closing decides after it |
| I12 | An order's total is the sum of its items, each item is its quantity times its price, and the order's payment expects exactly that total, in that currency, for that reference | Deferred database trigger, check constraint, unique keys |
| I13 | An order is created only with a new payment of its own, and in the same transaction | `ExpectedPayments` requires the caller's transaction; the trigger requires a PENDING payment; one order per payment |
| I14 | Orders and items never change | Privileges and triggers |

After every database test, the test suite checks I1, I3, I4, I8, I10 and I11 with its own SQL. The others have tests of their own. See [strategy.md](../testing/strategy.md).
