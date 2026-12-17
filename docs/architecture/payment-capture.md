# How a payment is captured

## Sequence

```mermaid
sequenceDiagram
    participant P as Provider
    participant W as Webhook endpoint
    participant I as Inbox worker
    participant DB as PostgreSQL
    participant R as Outbox relay
    participant M as Merchant

    P->>W: POST /webhooks/simpay (raw bytes, signature)
    W->>W: verify signature and timestamp
    W->>DB: insert provider_event, on conflict do nothing, COMMIT
    W-->>P: 200

    I->>DB: claim: attempts + 1, next attempt in 60 s, COMMIT
    rect rgb(235, 242, 250)
    Note over I,DB: one transaction
    I->>DB: lock event, check it is still RECEIVED
    I->>DB: lock the reports about this payment (advisory lock)
    I->>DB: lock payment, apply state machine, update
    I->>DB: insert journal entry and lines, release money from suspense
    I->>DB: insert outbox event
    I->>DB: mark event PROCESSED, COMMIT
    end

    R->>DB: claim outbox row, COMMIT
    R->>M: POST signed notification
    M-->>R: 2xx
    R->>DB: mark PUBLISHED, COMMIT
```

## Why the steps are separate transactions

| Step | Reason |
|---|---|
| Receive | The provider needs a quick answer. A 200 must mean the bytes are safe, and nothing more. |
| Claim | The attempt is counted before the work. If a message kills the process, the attempt is still on record, so it cannot loop forever. |
| Process | Payment, ledger and outbox must change together or not at all. |
| Publish | An HTTP call cannot be part of a database transaction, and must not hold one open. |

## What keeps it correct

Correctness comes from row locks, status checks and unique constraints. Time limits only decide how soon something is retried.

If a claim expires while its worker is still running, another worker may become interested in the same event:

- The first worker is inside its processing transaction. The event row is locked, and the other worker passes over it.
- The first worker has not started that transaction yet. The other worker claims the event, which raises `attempts`. When the first one tries to lock the event, its attempt number is outdated, and it stops before changing anything.
- The first worker has finished. The event is no longer RECEIVED, so there is nothing to claim.

In none of these cases is the same event applied twice.

## When the capture cannot be applied

The event is quarantined, and in the same transaction its money is booked to suspense. The advisory lock on provider and payment id makes sure that money is not booked to suspense while another worker captures it. A lock on the payment is not enough, because an unregistered payment has no row. [ADR 0013](adr/0013-book-unmatched-captures-to-suspense.md) has the details.

Locks are always taken in this order: event, reports about the payment, payment, journal.

## If the process dies

| Where | State left behind | What happens next |
|---|---|---|
| Before the inbox commit | Nothing. No 200 was sent. | The provider sends it again |
| After the inbox commit, before the 200 | Event RECEIVED | The redelivery is deduplicated; the event is processed |
| After the claim | Event RECEIVED, attempt counted | Claimed again after 60 s; quarantined if it was the tenth attempt |
| During processing | Rolled back by PostgreSQL | The same |
| After the processing commit | Payment, entry and outbox event all exist | The relay publishes |
| After the notification was sent, before it was marked | Outbox event PENDING | **Sent again with the same id**; DEAD if it was the fifteenth attempt, although the merchant has it |

The last row is why delivery is at least once and never exactly once. The sender cannot know whether the receiver got the message, so it sends again, and the receiver must deduplicate by `webhook-id`.

## A frozen process

A frozen process keeps its database connection and its locks. `SKIP LOCKED` would then make other workers pass over that row in silence. The application's database role has a 15-second transaction limit, so PostgreSQL ends the session and releases the locks.

A connection can also die without notice, for example when a firewall drops it. PostgreSQL's message never arrives then, so the driver gives up by itself after 20 seconds. Without that limit, the thread would wait until the next restart.

## Three layers against double posting

1. **Delivery.** The inbox is unique on provider, webhook id and body hash.
2. **Business.** A second webhook id for the same capture passes layer 1. The locks and the state machine stop it.
3. **Backstop.** One first capture entry per payment is a unique constraint. Reaching it means layers 1 and 2 have a bug, so the event is quarantined as `DATABASE_REJECTED`, an error is logged, and it is never ignored. Only a correction, which an operator asks for, adds further entries: see [ADR 0012](adr/0012-number-the-entries-of-a-fact.md).

The body hash is in the first key on purpose. If a provider reuses an id for different content, both versions are kept and evaluated. Without it, the second would get a 200 and vanish.

## Retries

| | Attempts | Waits | Then |
|---|---|---|---|
| Inbox | 10 | 5 s doubling to 10 min, about 31 min in total | QUARANTINED |
| Outbox | 15 | 5 s doubling to 1 h, about 5.4 h in total | DEAD |

Retrying cannot repair a wrong amount or unreadable JSON, so those are quarantined at once. Deadlocks, timeouts and lost connections are retried. An event for an unknown payment is also retried, because it may arrive before the payment is registered.

`attempts` never goes down. A requeue raises the limit instead, so the number still identifies one claim and a late worker cannot overwrite a newer one.

## Ordering

There is no global order. The outbox event carries the payment version. Versions go up, gaps are normal because not every change is announced, and a consumer must never wait for a missing number.
