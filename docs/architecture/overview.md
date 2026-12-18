# Architecture overview

LedgerFlow is one Spring Boot application and one PostgreSQL database. Inside the application, code is split into modules with checked boundaries.

## Context

```mermaid
flowchart LR
    P[Payment provider<br/>simulated] -- signed webhook --> L[LedgerFlow]
    O[Operator] -- HTTP Basic --> L
    L -- signed notification --> M[Merchant system<br/>simulated]
    L <--> D[(PostgreSQL)]
```

## Modules

```mermaid
flowchart LR
    orders --> payments
    orders --> audit
    payments --> ledger
    payments --> messaging
    payments --> audit
    messaging --> audit
```

| Module | Owns | Schema |
|---|---|---|
| `orders` | Sellers, orders and their items; creating an order registers its payment | `orders` |
| `payments` | Payment, state machine, webhook endpoint, inbox and its worker, unmatched captures, decisions of the operator about them | `payments` |
| `ledger` | Accounts, posting rules, journal, reversals, suspense account, trial balance | `ledger` |
| `messaging` | Outbox, relay, notification signing and sending | `messaging` |
| `audit` | Operator actions: who, what, why, when | `audit` |
| `shared` | Small value types that at least two modules need: `Money`, `WebhookSecret`, `Backoff` | none |

The top package `io.ledgerflow` holds only application-wide set-up: security, the size limit for operator requests, clock, and the start-up check of database privileges.

### Rules

- A module's public types in its top package are its API. Everything else is package-private or in a sub-package, and other modules may not use it.
- `payments` says what happened ("this payment was captured"). Only `ledger` knows which accounts that moves.
- Each module reads and writes only its own schema. One exception: an order has a foreign key to its payment, and the check that an order adds up reads `payments.payment`. It runs in the same direction as the Java dependency. See [ADR 0015](adr/0015-orders-own-module-tied-to-one-new-payment.md).
- `shared` accepts a type only if it is a value type without dependencies and two modules already need it.

`ModuleStructureTest` fails the build on cycles, undeclared dependencies and use of internals. It checks Java types. It cannot see a SQL string that reads another module's tables; reviewers must.

## Why payments calls the ledger directly

The capture and its journal entry must commit together. A method call inside one transaction gives exactly that. Publishing an event and posting later would create a window in which a payment is captured but the books do not know.

The ledger method refuses to run without an existing transaction, so it cannot be used wrongly by accident.

`orders` uses `payments` the same way. `ExpectedPayments` registers the payment of an order only inside the transaction that stores the order, so neither can exist without the other.

Corrections work the same way. `payments` locks the payment and hands over the fact, and `ledger` decides whether the posted entry agrees with it. See [ADR 0012](adr/0012-number-the-entries-of-a-fact.md).

## Background work

| Worker | Threads | Takes from | Does |
|---|---|---|---|
| Inbox worker | 2 | `payments.provider_event` | Applies provider events |
| Outbox relay | 1 | `messaging.outbox_event` | Sends notifications |

Both poll the database. Several application instances could run at once, because rows are claimed in the database and not in memory. That has not been tested with more than one instance at a time.

## Data access

JPA is used for `Payment`, an object with state and behaviour. The ledger, inbox and outbox use SQL through `JdbcClient`, because `SKIP LOCKED`, `ON CONFLICT` and deferred constraints are the design, and hiding them would hide the point.

Mixing the two has one trap: Hibernate delays its UPDATE until a flush. The payment is flushed explicitly before the outbox row is written, so the event carries the right version.

## Observability

- Each stored webhook gets a correlation id. It is saved in the inbox, the journal entry and the outbox event, and is on the log lines of its processing and delivery. The correction of an entry has an id of its own. It has to be stored, because the work crosses threads and process restarts.
- Logs are structured JSON.
- Metrics cover accepted and rejected webhooks, the age of the oldest waiting row, and the number of quarantined and dead rows. The last three are read from the database at each scrape, so they survive a restart. Names and meaning are in the [runbook](../operations/runbook.md).
- Tracing is deferred until there is a second service to trace into.
