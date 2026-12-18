# 0015. Put orders in a module of their own, tied by the database to one new payment

Status: accepted, 2026-12-18. Makes an exception to two rules of the [architecture overview](../overview.md) and the [schema](../../database/schema.md): each module reads and writes only its own schema, and there are no foreign keys between schemas.

## Context

LedgerFlow knew payments, but not what was sold or by whom. `order_reference` was free text. Fulfilment (LF-014) has to split held money among sellers, and refunds (LF-015) start from what was ordered. Both need orders whose total is beyond doubt.

## Decision

- **A module `orders` that may call `payments`, `audit` and `shared`.** `payments` knows nothing about orders, so a marketplace rule cannot break webhook processing. Its first public API is `ExpectedPayments`, which registers a payment only inside the caller's transaction (`Propagation.MANDATORY`).
- **One order, one expected payment, for its total.** The order, its items, the payment and both audit rows commit together, or nothing does.
- **The database decides whether an order adds up.** A deferred constraint trigger checks at commit, and again after every inserted item, that the total is the sum of the items and that the payment expects that amount, in that currency, for that reference. When the order row is checked, its payment must still be PENDING: an order cannot take over a payment that the provider has already reported on.
- **The exception to the schema rule.** `orders.customer_order.payment_id` is a foreign key to `payments.payment`, and the trigger reads that table. The SQL dependency runs in the same direction as the Java dependency, from `orders` to `payments`, and `payments` never reads `orders`. A payment row is never deleted, so the key costs nothing. Without the read, a second writer or a bug could tie an order to a payment for another amount, and the merchant would be told a reference the order does not have.
- **Orders and items never change.** The application may only read and insert. Triggers refuse updates, deletes and truncation, also by the owner, as for the journal. Changes after payment are refunds.
- **Unique keys decide races.** One order per reference, one order per payment. The loser of two requests at the same moment gets 409, and its payment is rolled back with it.
- **Operator request bodies are limited to 256 KiB**, before Spring reads them. A hundred items fit with room to spare. Without the limit, a body of a million items fills the heap before the check on the number of items runs.

## Decided by the owner on 2026-12-18

An order's payment can still be captured at another amount, if an operator accepts the amount the provider reported (LF-012). The books stay right: the captured amount is on 2100 for that payment. But splitting 1,000.00 among sellers when 950.00 arrived would drive 2100 negative. **LF-014 fulfils an order only if its payment was captured at exactly the order total.** Other orders stay visible and are settled through refunds (LF-015).

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Orders inside `payments` | Webhook processing would grow with every marketplace rule |
| `payments` calls `orders` | The lower module would depend on the higher one |
| Remove `POST /api/v1/payments` | Softens F1 and LF-003; about 100 tests and the demo use it |
| Check the totals only in Java | A second writer, or a bug, could store an order that does not add up |
| A copy of the payment's amount in `orders`, kept in step by events | Two truths, and a window between them. The check would compare the order with a copy. |
| Refuse to accept another amount for an order's payment | The money would stay in suspense with no way out: an order cannot change, and its payment cannot be registered again |
| An UPDATE privilege so that an order can be marked as fulfilled | Fulfilment can record its outcome in a table of its own, which keeps orders insert-only |

## Consequences

- `ModuleStructureTest` checks the Java direction. The SQL in the trigger is checked only by review and by `OrderConstraintsIT`.
- A payment registered without an order can be captured, but cannot be split among sellers. The invariant is "every order has one payment with its total", not "every payment has an order".
- One order reference can still be on several payments, through `POST /api/v1/payments`. The merchant has to rely on `paymentId`, not on the reference.
- A new payment attempt under a new provider payment id needs a new order.
- Sellers have a name and nothing else. Two sellers with names that look alike cannot be told apart by name, so before payouts, a seller is chosen by id.
- Rows that are only inserted cannot be locked with `FOR UPDATE` by the application. LF-014 has to lock something else, such as the payment or a row of its own.
