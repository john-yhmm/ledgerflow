# 0010. Orders, items and sellers

2026-12-18. Feature LF-013. Status: implemented and tested.

## Problem

Business: LedgerFlow knew payments, but not what was sold or by whom. Fulfilment (LF-014) has to split held money among sellers, and refunds (LF-015) start from what was ordered.

Engineering: store orders whose total cannot be doubted. The order, its items and its payment must agree, also when two requests race, a commit fails, or something writes to the database without the application.

## Design

[ADR 0015](../architecture/adr/0015-orders-own-module-tied-to-one-new-payment.md) explains the decision. One order from two sellers:

| Line | Seller | Item | Quantity | Price | Amount |
|---|---|---|---|---|---|
| 1 | Siam Tea House | green tea | 2 | 250.00 | 500.00 |
| 2 | Chiang Mai Pottery | teapot | 1 | 800.00 | 800.00 |
| | | | | **Total** | **1,300.00** |

Creating it stores, in one transaction: the payment of 1,300.00 with the order's reference, its audit row, the order, both items, and the order's audit row. The ledger does not change: nothing has been captured yet. When the provider reports the capture, it is booked as before, 1100 debit, 2100 credit.

The application works out the total with `Math.multiplyExact` and `addExact`, so an overflow is a 400 and never a wrong total. The database does not trust that. At commit, a trigger compares the total with the items, and the payment with the total, currency and reference.

## What the database guarantees

| Attempt, as the application or through SQL | Refused by |
|---|---|
| Items that do not add up to the total, or no items | `customer_order_adds_up` |
| An item that is not its quantity times its price, also beyond 64 bits | `order_item_amount_is_quantity_times_price`, compared as `numeric` |
| An order whose payment expects another amount, currency or reference | `customer_order_matches_payment` |
| An order for a payment that the provider has reported on already | `customer_order_payment_is_new` |
| An item added after an early `SET CONSTRAINTS ... IMMEDIATE`, or in a later transaction | The check runs again for every inserted item |
| A second order with one reference or for one payment | Unique keys |
| Changing, deleting or truncating an order or item, also as the owner | Privileges and triggers |

## The race

Two requests create an order with the same reference at the same moment. Each registers its payment, then inserts its order. The second insert waits for the first transaction on the unique key. If the first commits, the second finds a conflict, gets 409, and rolls back its payment with it. A count beforehand would not help: under READ COMMITTED, both counts see nothing. The same holds for one provider payment id. Both races are forced in a test. The test creates the first order in a transaction that it keeps open, sends the second request, and waits until `pg_stat_activity` shows it waiting. Then it commits the first, and the second gets 409. Or it rolls the first back, and the second is created. Either way, one order and one payment remain.

## Removal checks

**Round 1: 28 changes, one at a time in a copy. 24 were noticed.**

| Not noticed | Why |
|---|---|
| No check on items | My change only renamed the trigger. It removed nothing, so the round proved nothing about it. Removing the check for real ("item check never runs") was noticed. |
| Orders without items allowed by the request check | The test helper built bodies with a regular expression and made broken JSON for `"items": []`. The case got 400 for the wrong reason. The helper now builds a JSON tree, and each case names the refused field. |
| Description with format characters allowed | No test text had a letter as well as a format character, and a format character alone fails the letter rule anyway. `tea` followed by U+202E and `Alice` followed by U+200B are tested now. |
| Items read in any order | The read-back did not check line numbers. It does now. |

**Round 2: 17 changes, after the review fixes. All 17 were noticed.** They covered the three real gaps above, and each protection added after the review: comparing the reference, the payment that is new, the four owner triggers, the size limit (none, no early refusal, chunks not limited, one byte too small), reading the right order by id and by reference, and the audit row's subject.

## What the review changed

Four read-only reviewers found no blocker.

| Finding | Before | Now |
|---|---|---|
| An order could take over a payment of the same amount that was registered for another reference, or already captured | The merchant would be told another reference; a payment registered on its own could be split among sellers | `V20` compares the reference and requires a PENDING payment |
| The owner could change orders | Only privileges protected them | Triggers, as for the journal |
| No limit on the size of operator requests | A million items would fill the heap before the check on 100 items | 256 KiB before Spring reads the body |
| A retry after a lost answer | Got `PAYMENT_ALREADY_REGISTERED` and could not find the order | `GET /api/v1/orders?orderReference=` |
| `SELLER_NOT_FOUND` meant 404 on the path and 409 in an order | One code, two statuses | `ORDER_SELLER_NOT_FOUND` for the order |
| The test helper made broken JSON | See round 1 | JSON tree, valid twin |
| Reading did not show which order was read | One order in the test | Two orders, id and line order checked |
| No test for the failing audit row of an order, a negative item hidden by the sum, line 101, NUL, lone surrogates, 200 against 201 characters with a letter beyond 16 bits | Not tested | Tested |

**Not changed:**

| Suggestion | Reason |
|---|---|
| Refuse another amount for an order's payment | Decided by the owner on 2026-12-18: the money would be stuck in suspense. LF-014 fulfils only orders captured at exactly their total. |
| Forbid one reference on several payments | `POST /api/v1/payments` is a requirement (F1, LF-003). Written down; the merchant relies on the payment id. |
| Refuse look-alike seller names | Needs a list of confusable characters, and does not stop a wrong choice by id. Before payouts: second approval (LF-019). |
| Rounding per seller, rates with a start date, 64-bit room for rate arithmetic | Belong to LF-014 |

## Evidence

- `./scripts/verify.sh full` at `ecaec8c`: FULL PASS, 177 unit tests and 642 database tests.
- Both removal rounds above, in throwaway copies that were removed afterwards.
- In a throwaway copy, a database used on `main` (the demo, and a capture of another amount in suspense) was upgraded from `V18` to `V20`. The balances did not change: 1100 1,450.00, 2100 1,000.00, 2900 450.00. An order of 1,300.00 from two sellers was then created through the API and its capture sent twice by the simulator. The payment was CAPTURED once at 1,300.00, 2100 rose to 2,300.00, debits and credits were equal, and the log had no error. The copy and its database were removed afterwards.

## Limits

- One order, one payment. A new payment attempt under a new provider payment id needs a new order.
- A payment registered on its own cannot be split among sellers.
- No editing, cancelling or listing of orders or sellers. The operator screen (LF-023) will need lists.
- Sellers have only a name and cannot log in until LF-019.
- An order's payment captured at another amount is right in the books, but will not be fulfilled automatically.
- Insert-only rows cannot be locked with `FOR UPDATE` by the application. LF-014 has to lock something else.
