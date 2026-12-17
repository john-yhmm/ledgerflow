# 0004. Claiming and processing an event

2026-12-17. Features LF-005 and LF-006. Status: implemented and tested. [Note 0005](0005-delivery-and-crashes.md) has the tests that run the packaged application with its background workers and kill it.

## Problem

Business: one capture must change the payment, the ledger and the merchant's notification together, once, even if two workers pick it up or the process dies half-way. Money that cannot be booked must not disappear.

Engineering: a worker can die, freeze, or be too slow at any line. No timeout can tell these apart.

## Design

**Claim** is one short transaction: take a due event, add 1 to `attempts`, hide the event for 60 seconds, commit.

**Process** is another: lock the event, lock the payment, apply the state machine, post the entry, write the outbox event, finish the event, commit.

| Mechanism | Job |
|---|---|
| `attempts`, committed before the work | An event that kills the process still uses up its attempts, so it cannot come back forever |
| `next_attempt_at` 60 s ahead | Hides the event while it is worked on. If the worker dies, it becomes due again by itself. |
| Row lock on the event | Two workers cannot apply the same event |
| `attempts` compared when locking | A worker that was overtaken stops before it changes anything |
| Row lock on the payment | Two different events for one payment run one after the other |
| `SKIP LOCKED` | Workers take other work and do not queue up |

The claim is about **when** something is tried. The locks are about **correctness**. If the 60 seconds were far too short, the result would still be right.

## When processing fails

| Failure | Treatment |
|---|---|
| Unreadable or contradictory content | Quarantine at once; trying again cannot help |
| Invalid data or broken constraint (SQLSTATE 22, 23) | Quarantine at once and log an error: this is a bug |
| Anything else: deadlock, timeout, lost connection, unknown payment | Try again after 5 s, 10 s, 20 s ... up to 10 min; quarantine after ten attempts |

`@Transactional` sits on `EventProcessor`, and the failure is caught in `InboxWorker`. They must be two objects. A commit can fail after the last line of the method, and only a caller outside the transaction sees that.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Claim and work in one transaction | One commit less. But if the event kills the process, the count is rolled back too, and the event returns forever. |
| A `PROCESSING` status | After a crash the row stays in it, so somebody needs a rule for "too long", which is the same timeout with more states |
| Only a claim with a timeout, no locks | A slow worker and its successor would both apply the event |
| SERIALIZABLE | Finds the conflict too, but then every transaction must be repeatable. One lockable row is simpler here. |
| Kafka or RabbitMQ | Adds a system to run, and the consumer still has to deduplicate |

## Evidence

Each mechanism was removed or broken in a copy of the code.

| Removed or broken | Tests that failed |
|---|---|
| Event lock | 2 |
| `SKIP LOCKED` on the event lock | 1 |
| Status check while locking | 1 |
| Attempt check while locking | 1 |
| Payment lock | 1 |
| `SKIP LOCKED` in the claim | 1 |
| Claim separate from the work | 2 |
| 60-second hiding | 1 |
| Limit for events that never report back | 1 |
| Attempt check in failure reports | 1 |
| Status check in failure reports | 1 |
| Permanent errors quarantined at once | 1 |
| Flush before the outbox event | 16 |
| Outbox event in the same transaction | 1 |
| Ledger entry in the same transaction | 2 |
| Outbox event at all | 16 |
| Counting on after a requeue | 1 |
| Requeue only from quarantine | 2 |
| Audit of a requeue | 2 |
| Same money counted once in the total | 1 |
| Decimal amounts refused | 5 |

Two techniques worth remembering:

- **One transaction, proven.** PostgreSQL stores in each row which transaction wrote it (`xmin`). The test checks that payment, entry, outbox event and inbox event all carry the same one.
- **A failing commit, on purpose.** The test adds a trigger that raises an error only at commit. The code has then finished without any error, and everything must still be gone.

## A flaw found while writing it

The first version locked the event without comparing `attempts`. A worker whose claim had been taken over could then do the whole job and fail to mark the event as finished. The money would have been right, but the event would have been recorded as "nothing new". The attempt number is now part of the lock.

## Limits

- *Since LF-012, quarantined money is on a suspense account, and an operator can accept another amount. See [note 0008](0008-suspense.md). The next two points were true before.*
- An operator cannot close a quarantined event, only requeue it. If the registered amount was wrong, a requeue ends in quarantine again. Booking such money needs the suspense account (LF-012).
- Quarantined money is not in the ledger. The operator's list shows its total.
- Two application instances at once have not been tested. The claims are in the database, so it should work.

## In an interview

"I separate the claim from the work. The claim commits a counter, so a message that crashes the process is still counted. The work is one transaction with a row lock on the event and on the payment. The claim's timeout decides when something is retried, and the locks decide that it is correct. If the timeout is wrong, I lose time, not money."
