# Database schema

One PostgreSQL schema per module. The migrations in `backend/db/migration` are the authority; this document explains them.

```mermaid
erDiagram
    ledger_account ||--o{ journal_line : "account_code"
    journal_entry |o--o| journal_entry : "previous_revision"
    journal_entry ||--|{ journal_line : "entry_id"
    journal_entry {
        uuid id PK
        text posting_type UK
        uuid source_id UK
        smallint revision UK
        boolean is_reversal
        smallint previous_revision FK
        bigint total_minor
        timestamptz effective_at
        date accounting_date
        timestamptz posted_at
        uuid correlation_id
    }
    journal_line {
        uuid entry_id PK
        smallint line_no PK
        char account_code FK
        char side
        bigint amount_minor
        uuid payment_id
    }
    ledger_account {
        char code PK
        text name
        text type
        char currency
    }
```

There is one foreign key between schemas: an order names its payment (`customer_order_payment_exists`), and the check that an order adds up reads that payment. It points the same way as the Java dependency, from `orders` to `payments` ([ADR 0015](../architecture/adr/0015-orders-own-module-tied-to-one-new-payment.md)). There are no others. `journal_entry.source_id` will point to different kinds of business facts (captures, refunds, settlements), so no single foreign key could describe it. The independent checks in the test suite cover the link instead.

## ledger

| Column | Meaning | Rule |
|---|---|---|
| `ledger_account.code` | Four-digit account code, used as the key | Never changes; posted lines refer to it |
| `journal_entry.posting_type` | Kind of posting | `PAYMENT_CAPTURE` or `UNMATCHED_CAPTURE` |
| `journal_entry.source_id` | The business fact recorded: the payment, or the row in `payments.unmatched_capture` | Unique together with `posting_type` and `revision` |
| `journal_entry.revision` | Position in the history of this fact. Odd: a posting. Even: the reversal of the entry before it. | Starts at 1, no gaps |
| `journal_entry.is_reversal`, `previous_revision` | Calculated by PostgreSQL from `revision` | Nobody can set them |
| `journal_entry.total_minor` | Total in satang | Above 0; debits and credits must each equal it |
| `journal_entry.effective_at` | When the capture happened, from the provider. For a reversal, when it was made. For suspense without a believable time, when the webhook arrived. | |
| `journal_entry.accounting_date` | That time as a day in Bangkok | Not before 2026-01-01, and not before that day. Corrections and releases from suspense count on the day they are made. |
| `journal_entry.posted_at` | Database time | The application has no privilege to set it |
| `journal_line.side` | `D` or `C` | |
| `journal_line.amount_minor` | Amount in satang | Above 0 |
| `journal_line.payment_id` | Which payment this line concerns | NULL while the money is in suspense, and only possible on 1100 and 2900. Needed later to see which payments are still open on 1100. |

## payments

`payment` holds what we expect and the most advanced state the provider has reported.

| Column | Meaning | Rule |
|---|---|---|
| `provider`, `provider_payment_id` | The provider's name for this payment | Unique together. Every webhook refers to it. |
| `order_reference` | The order it pays for | Not unique. A payment registered with an order has its reference, and no other order can name it. A payment registered on its own may share a reference with others, so the merchant must rely on the payment id. |
| `amount_minor`, `currency` | What we expect to be captured | The application cannot update them |
| `status` | PENDING, AUTHORIZED, FAILED or CAPTURED | Only moves to a higher rank |
| `captured_at`, `captured_amount_minor` | When and how much the provider really captured | Set exactly when `status` is CAPTURED, and never changed again. The amount differs from `amount_minor` only if an operator accepted it. |
| `version` | Goes up by one with each stored change | Managed by JPA |
| `created_at` | Database time | The application cannot set it |

Hibernate compares its mapping with this table at start-up and stops the application if they differ. It never changes the schema.

`provider_event` is the inbox: every verified webhook, exactly as it arrived.

| Columns | Meaning | Rule |
|---|---|---|
| `provider`, `webhook_id`, `body`, `sent_at`, `signature`, `key_id`, `received_at` | Evidence | The application cannot update them |
| `body_sha256` | Calculated by PostgreSQL from `body` | Unique with `provider` and `webhook_id` |
| `correlation_id` | Created when the webhook is stored | Copied to everything it causes |
| `status`, `reason_code`, `finished_at` | RECEIVED, PROCESSED, IGNORED, QUARANTINED or CLOSED, and why | A reason is required for the last three. CLOSED keeps the reason and time of the quarantine, comes only from QUARANTINED and never changes again. |
| `attempts`, `attempt_limit`, `next_attempt_at`, `last_error` | Claims and retries | `attempts` never goes down |
| `event_type`, `provider_payment_id`, `reported_amount_minor`, `reported_currency`, `occurred_at` | What the body says | NULL if missing, unreadable or not read yet |

`unmatched_capture` is the money in suspense: one row for each capture, although several events may report it.

| Columns | Meaning | Rule |
|---|---|---|
| `id` | The `source_id` of the suspense entry | |
| `provider`, `provider_payment_id`, `occurred_at`, `amount_minor`, `currency` | What makes two reports the same capture | Unique together with the next column. Two missing times count as equal. Only THB. |
| `unreadable_in_event` | The event, if the payment id could not be read | Set exactly then. Keeps two such captures apart. |
| `created_at` | Database time | |
| `released_at` | When the money left suspense: with its payment, or because the last event about it was closed | NULL while it is there. Never changed again. |

## orders

What was sold, by whom, and the one payment that pays for it. The application can read and insert, nothing else. Orders and items never change: triggers refuse updates, deletes and truncation, also by the owner.

| Table and columns | Meaning | Rule |
|---|---|---|
| `seller.id`, `name` | A business that sells through the marketplace | Name 1 to 200 characters. Names need not be unique; a seller is chosen by id. |
| `customer_order.order_reference` | The merchant's name for the order | Unique, 1 to 64 characters. Equal to the reference of its payment. ("order" is a reserved word in SQL.) |
| `customer_order.payment_id` | The one payment that pays for the order | Unique, and a foreign key to `payments.payment`. That payment expects the order's total and currency, and was PENDING when the order was stored. |
| `customer_order.total_minor`, `currency` | What the customer pays | Above 0, only THB. The sum of the item amounts. |
| `order_item.order_id`, `line_no` | Which line of which order | Key; line 1 to 100 |
| `order_item.seller_id` | Who sells this item | Foreign key to `seller` |
| `order_item.description` | What is sold | 1 to 200 characters |
| `order_item.quantity`, `unit_price_minor`, `amount_minor` | How many, at what price, and the product | All above 0. The amount equals quantity times price, compared as `numeric` so that an overflow is this violation and not another one. |

## messaging

`outbox_event` is the outbox: what the merchant must be told.

| Columns | Meaning | Rule |
|---|---|---|
| `id` | Sent as `webhook-id` | The same for every delivery attempt |
| `type`, `subject_id` | What happened to which object | Unique together: one `payment.captured` per payment |
| `payload` | The exact text that is signed and sent | Text and not `jsonb`, which would rearrange it. The application cannot update it. |
| `correlation_id` | From the webhook that caused it | |
| `status`, `finished_at` | PENDING, PUBLISHED or DEAD | |
| `attempts`, `attempt_limit`, `next_attempt_at`, `last_error` | As in the inbox | |

## audit

`operator_action` records who did what to which object, when, and why. The application can only insert rows. It cannot read, change or delete them. A reason is required for everything except registering a payment, a seller or an order.

## Why constraints exist although Java also validates

Java protects one code path. The database protects the data from every path, including bugs, scripts and two transactions that cannot see each other. Two examples:

- Two workers can both check "no entry exists for this payment" and both be right. Only a unique constraint makes the second insert fail.
- An entry is written as several rows. Only a check at commit sees the finished entry.

## The triggers

| Trigger | When it runs | What it does |
|---|---|---|
| `journal_entry_balanced`, `journal_line_balanced` | Once per inserted row, at commit or at `SET CONSTRAINTS ... IMMEDIATE` | Compares the debits and the credits of that entry with its total |
| `journal_entry_reversal_is_mirror` | Once per inserted reversal, at the same times | Compares the reversal with the entry before it. Refuses incomplete reversals, because any writer may run the check early. |
| `journal_entry_immutable`, `journal_line_immutable` | Once per statement, before it | Refuses update, delete and truncate |
| `payment_captured_once`, `unmatched_capture_released_once` | Once per updated row, before it | Refuses to change what was captured, or a release |
| `customer_order_adds_up`, `order_item_adds_up` | Once per inserted order or item, at commit or at `SET CONSTRAINTS ... IMMEDIATE` | Compares the order's total with its items, and with the amount, currency and reference of its payment. For the order row, also that the payment was still PENDING. An item inserted after an early check queues the check again. |
| `customer_order_never_changes`, `order_item_never_changes` | Once per updated or deleted row, before it | Refuses it |
| `customer_order_never_truncated`, `order_item_never_truncated` | Once per truncate, before it | Refuses it |

Violations have names, so code and tests can tell them apart:

| Violation | SQLSTATE | Constraint name |
|---|---|---|
| Entry not balanced | `23514` | `journal_entry_balanced` |
| Change to a posted row | `23001` | `journal_is_immutable` |
| Second entry for one fact with the same revision | `23505` | `journal_entry_one_per_fact` |
| Revision without the one before it | `23503` | `journal_entry_follows_previous` |
| Reversal that is no exact mirror | `23514` | `journal_entry_reversal_is_mirror` |
| Reversal that counts before the entry it reverses | `23514` | `journal_entry_reversal_not_before_original` |
| Correction that counts on a past day | `23514` | `journal_entry_correction_not_backdated` |
| Date before the books open | `23514` | `journal_entry_within_books` |
| Date before the day of the event in Bangkok | `23514` | `journal_entry_not_backdated` |
| Payment registered twice | `23505` | `payment_one_per_provider_payment` |
| Line without a payment on another account than 1100 and 2900 | `23514` | `journal_line_payment_known` |
| Captured amount missing, or set without a capture | `23514` | `payment_money_when_captured` |
| Captured payment changed | `23001` | `payment_captured_once` |
| Release changed | `23001` | `unmatched_capture_released_once` |
| Closed event changed | `23001` | `provider_event_closed_once` |
| Event closed that is not quarantined | `23001` | `provider_event_closed_from_quarantine` |
| Event closed or quarantined without a reason | `23514` | `provider_event_reason_given` |
| Order whose items do not add up to its total, or without items | `23514` | `customer_order_adds_up` |
| Order whose payment expects another amount, currency or reference | `23514` | `customer_order_matches_payment` |
| Order whose payment the provider has reported on already | `23514` | `customer_order_payment_is_new` |
| Item amount that is not quantity times price | `23514` | `order_item_amount_is_quantity_times_price` |
| Second order with one reference | `23505` | `customer_order_one_per_reference` |
| Second order for one payment | `23505` | `customer_order_one_per_payment` |
| Order for a payment, or item for a seller, that does not exist | `23503` | `customer_order_payment_exists`, `order_item_seller_exists` |
| Order or item changed, deleted or truncated | `23001` | the trigger's name, for example `customer_order_never_changes` |

**What the triggers cannot stop:** a superuser can switch them off, and the owner can disable or drop them. A seller's name has no trigger; the owner could change it. The application is neither, and it refuses to start if its role could change journal rows.

## Indexes

| Index | Serves |
|---|---|
| `journal_entry` unique on (`posting_type`, `source_id`, `revision`) | One entry per fact and revision; history of a payment |
| `journal_line` primary key (`entry_id`, `line_no`) | Balance check, reading an entry |
| `provider_event` unique on (`provider`, `webhook_id`, `body_sha256`) | One row per delivery |
| `provider_event` on `next_attempt_at`, only RECEIVED rows | The worker looking for due work |
| `provider_event` on `received_at`, only QUARANTINED rows | The operator's list |
| `provider_event` on (`provider`, `provider_payment_id`), only RECEIVED and QUARANTINED rows | Closing: other open events about the same capture |
| `provider_event` on `finished_at`, only FAILED_AFTER_CAPTURE rows | The metric that counts them |
| `outbox_event` unique on (`type`, `subject_id`) | One announcement per payment |
| `outbox_event` on `next_attempt_at`, only PENDING rows | The relay looking for due work |
| `outbox_event` on `created_at`, only DEAD rows | The operator's list |
| `payment` unique on (`provider`, `provider_payment_id`) | One payment per provider payment; finding the payment for a webhook |
| `unmatched_capture` unique on what identifies a capture | One row per capture; the release; the operator's list |
| `unmatched_capture` on `unreadable_in_event`, where it is set | The operator's list |
| `customer_order` unique on `order_reference` | One order per reference; finding an order after a lost answer |
| `customer_order` unique on `payment_id` | One order per payment |
| `order_item` primary key (`order_id`, `line_no`) | Reading an order in line order; the check that it adds up |

An index is added when a query needs it, not in advance: each one slows every insert. There is none on `journal_line.account_code`, because the trial balance reads every line anyway. That makes it slower as the journal grows; nobody has measured when this matters.
