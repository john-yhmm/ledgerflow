# Database schema

One PostgreSQL schema per module. The migrations in `backend/db/migration` are the authority; this document explains them. Sections marked *planned* have no migration yet.

```mermaid
erDiagram
    ledger_account ||--o{ journal_line : "account_code"
    journal_entry ||--|{ journal_line : "entry_id"
    journal_entry {
        uuid id PK
        text posting_type UK
        uuid source_id UK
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

There are no foreign keys between schemas. `journal_entry.source_id` will point to different kinds of business facts (captures, refunds, settlements), so no single foreign key could describe it. The independent checks in the test suite cover the link instead.

## ledger

| Column | Meaning | Rule |
|---|---|---|
| `ledger_account.code` | Four-digit account code, used as the key | Never changes; posted lines refer to it |
| `journal_entry.posting_type` | Kind of posting | Only `PAYMENT_CAPTURE` so far |
| `journal_entry.source_id` | The business fact recorded; for a capture, the payment id | Unique together with `posting_type` |
| `journal_entry.total_minor` | Total in satang | Above 0; debits and credits must each equal it |
| `journal_entry.effective_at` | When the capture happened, from the provider | |
| `journal_entry.accounting_date` | That time as a day in Bangkok | |
| `journal_entry.posted_at` | Database time | The application has no privilege to set it |
| `journal_line.side` | `D` or `C` | |
| `journal_line.amount_minor` | Amount in satang | Above 0 |
| `journal_line.payment_id` | Which payment this line concerns | Needed later to see which payments are still open on 1100 |

## payments, messaging, audit (*planned*)

| Table | Purpose |
|---|---|
| `payments.payment` | Expected amount and current state |
| `payments.provider_event` | Inbox |
| `messaging.outbox_event` | Outbox |
| `audit.operator_action` | Operator actions |

## Why constraints exist although Java also validates

Java protects one code path. The database protects the data from every path, including bugs, scripts and two transactions that cannot see each other. Two examples:

- Two workers can both check "no entry exists for this payment" and both be right. Only a unique constraint makes the second insert fail.
- An entry is written as several rows. Only a check at commit sees the finished entry.

## The two kinds of triggers in `ledger`

| Trigger | When it runs | What it does |
|---|---|---|
| `journal_entry_balanced`, `journal_line_balanced` | Once per inserted row, at commit or at `SET CONSTRAINTS ... IMMEDIATE` | Compares the debits and the credits of that entry with its total |
| `journal_entry_immutable`, `journal_line_immutable` | Once per statement, before it | Refuses update, delete and truncate |

Violations have names, so code and tests can tell them apart:

| Violation | SQLSTATE | Constraint name |
|---|---|---|
| Entry not balanced | `23514` | `journal_entry_balanced` |
| Change to a posted row | `23001` | `journal_is_immutable` |
| Second entry for one fact | `23505` | `journal_entry_one_per_fact` |

**What the triggers cannot stop:** a superuser can switch them off, and the owner can disable or drop them. The application is neither, and it refuses to start if its role could change journal rows.

## Indexes

| Index | Serves |
|---|---|
| `journal_entry` unique on (`posting_type`, `source_id`) | One entry per fact; lookup by payment |
| `journal_line` primary key (`entry_id`, `line_no`) | Balance check, reading an entry |

An index is added when a query needs it, not in advance: each one slows every insert. There is none on `journal_line.account_code`, because the trial balance reads every line anyway. That makes it slower as the journal grows; nobody has measured when this matters.
