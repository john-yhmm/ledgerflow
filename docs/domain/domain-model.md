# Domain model

## Objects

```mermaid
erDiagram
    PAYMENT ||--o{ PROVIDER_EVENT : "is reported on by"
    PAYMENT ||--o{ JOURNAL_ENTRY : "is captured as"
    JOURNAL_ENTRY ||--|{ JOURNAL_LINE : has
    LEDGER_ACCOUNT ||--o{ JOURNAL_LINE : "is moved by"
    PAYMENT ||--o| OUTBOX_EVENT : "is announced by"
```

- **Payment**: what we expect, and its current state. The expected amount and currency never change after registration.
- **Provider event**: evidence. The stored bytes and signature never change; only the processing columns do.
- **Journal entry**: the financial truth. Nothing about it ever changes. A wrong one is reversed and posted again, so a payment can have several, of which one is current.
- **Outbox event**: an obligation to tell the merchant.

The lines in the diagram are relationships between ideas. Between modules they are not foreign keys; see [schema.md](../database/schema.md).

## Payment lifecycle

| Event | PENDING | AUTHORIZED | FAILED | CAPTURED |
|---|---|---|---|---|
| authorized | AUTHORIZED | ignore | ignore | ignore |
| failed | FAILED | FAILED | ignore | ignore, count it |
| captured, amount matches | CAPTURED + post | CAPTURED + post | CAPTURED + post | same time: ignore; other time: quarantine |
| captured, amount or currency differs | quarantine | quarantine | quarantine | quarantine |

The states have a rank: PENDING, AUTHORIZED, FAILED, CAPTURED. An event can only move a payment to a higher rank. The final state is therefore the highest rank ever reported, and taking a maximum does not depend on order or on repetition. That is why duplicates and reordering are harmless.

**A capture at another time is not a repetition.** The same capture reported twice carries the same time, even under another webhook id. Another time means that the provider may have charged the customer twice. The first capture that we process is posted, and the other one goes to quarantine as `SECOND_CAPTURE`. The status still does not depend on the order. Which of the two times is in the books does, and that is why a person is told.

**Assumption:** `failed` describes one attempt and is not final. A customer whose card is declined may try again on the same provider payment. Stripe PaymentIntents work this way. If the provider reports a capture, we record it even after a failure, because the money exists.

**Consequence to know about:** after `failed`, a new `authorized` is ignored, so the payment shows FAILED until the capture arrives. The final state is right; the state in between can look pessimistic.

## Provider event lifecycle

| Status | Meaning | Next |
|---|---|---|
| RECEIVED | Stored, waiting or being retried | any of the others |
| PROCESSED | Changed the payment | final |
| IGNORED | Valid, but nothing to do: duplicate, outdated, or a type we do not handle and that carries no amount | final |
| QUARANTINED | Contradicts what we know, cannot be read, or ran out of attempts | RECEIVED, by operator requeue |

## Invariants

| # | Rule | Enforced by |
|---|---|---|
| I1 | Every journal entry has debits = credits = its total, and the total is above zero | Database trigger and check constraints |
| I2 | Journal rows are never updated or deleted | Database triggers and privileges |
| I3 | A payment is CAPTURED exactly when it has one current capture entry for the same amount | One transaction, payment row lock, unique constraint. A reversal without a new posting is prevented only by the application. |
| I4 | A CAPTURED payment has exactly one `payment.captured` outbox event | Same transaction, unique constraint |
| I5 | A webhook answered with 200 is stored | Commit before response |
| I6 | The expected amount and currency of a payment never change | Column privileges, no update mapping |
| I7 | Every operator change has an audit row | Same transaction |
| I8 | A fact has at most one posting that is not reversed, and a reversal is an exact mirror | Unique key, foreign key to the previous revision, database trigger |

After every database test, the test suite checks I1, I3, I4 and I8 with its own SQL. The others have tests of their own. See [strategy.md](../testing/strategy.md).
