# Explaining LedgerFlow

Short answers to the questions an interviewer is likely to ask. Each points to the evidence. Practise with `/explain-and-defend`.

## The project in one minute

"LedgerFlow simulates how a marketplace receives payments. A provider reports a capture by webhook. The system verifies and stores the webhook, updates the payment, posts a double-entry journal entry and tells the merchant. The hard part is that webhooks come twice, late and in the wrong order, and that the process can die at any line. I can show a test that kills the packaged application inside the transaction and restarts it, and the ledger still has exactly one entry."

Add the honest part yourself, before somebody asks: it uses synthetic data, no accountant has reviewed the model, and it has not been load-tested.

## Questions

**Is this exactly-once?**
No. The merchant gets each notification at least once. If the answer is lost, I cannot know whether the message arrived, so I send it again with the same id, and the merchant has to ignore ids it knows. Inside my own database the effect happens once, because it is one transaction protected by locks and unique keys.
*Evidence: `CrashRecoveryIT`, `OutboxRelayIT`.*

**How do you stop double posting?**
Three layers. The inbox has a unique key on provider, id and body hash. The payment row is locked, and its state machine lets it become CAPTURED only once. The ledger has a unique key per payment and revision. The third should never be reached. If it is, that is a bug: the event is quarantined and an error is logged.
*[Note 0004](../engineering-notes/0004-claim-and-process.md)*

**Events arrive in the wrong order. What happens?**
The states have a rank, and a payment only moves up. The status is a maximum, and a maximum does not depend on order. One thing does: if the provider reports two captures with different times, the first one processed is posted. The second is not hidden, it goes to a person, because the customer may have been charged twice.
*[Note 0002](../engineering-notes/0002-payment-state.md)*

**Why not process the webhook inside the request?**
Then my retries depend on the provider's schedule, and one faulty event makes my endpoint look broken. I store, answer 200, and process afterwards. The price is a worker and a short delay.
*[ADR 0006](../architecture/adr/0006-store-webhooks-first-process-them-later.md)*

**Why no Kafka?**
There is one application, and nobody else reads these events. PostgreSQL gives me the queue in the same transaction as the data. With Kafka I would still need the outbox and the deduplication, and one more system to run. I would change my mind with several independent consumers, or a volume that one database cannot queue.
*[ADR 0002](../architecture/adr/0002-use-postgresql-for-data-queues-and-locking-no-message-broker.md)*

**What if a worker just freezes?**
PostgreSQL ends its transaction after 15 seconds and releases the locks, because the application's role has a time limit. If the network dies silently, the driver gives up after 20 seconds. After 60 seconds another worker takes the event. If the frozen one wakes up, its attempt number is outdated, and it stops before changing anything.

**Why is the balance check in the database and not in Java?**
Java protects one code path. The rule must hold for every writer. It is a deferred trigger, because an entry is several rows and is incomplete until the last one.
*[Note 0001](../engineering-notes/0001-ledger-posting.md)*

**An entry is wrong. What do you do?**
I never change it. I post the exact reversal and a new entry in one transaction, and all three stay visible. The entries of a payment are numbered, and a foreign key makes it impossible to post a replacement before the reversal exists, so the money can never count twice. The operator gives only a reason: the entry is recalculated from the payment. My first trigger for this could be tricked with `SET CONSTRAINTS`. The review found that, and I can show the test.
*[Note 0007](../engineering-notes/0007-corrections.md)*

**Why READ COMMITTED?**
Every rule here depends on one row that I can lock, on a unique key, or on an advisory lock where the row does not exist yet. For payouts it would not be enough: a balance is a sum over many rows, and two payouts could both see enough money. There I would lock a row per seller or use SERIALIZABLE.
*[ADR 0008](../architecture/adr/0008-use-read-committed-with-explicit-row-locks.md)*

**Why is the commission not booked at capture?**
The webhook proves one thing: the money was captured. It does not prove that the order was delivered. A refund before delivery then never touches revenue.
*[Accounting model](../domain/accounting-model.md)*

**How do you know your tests are any good?**
I removed each protection and looked at whether a test fails. Then independent reviewers looked for changes that would still survive, and found some: an entry could have been booked on the wrong day without any test noticing. Those gaps are closed. Race tests do not just start threads: they hold a lock and wait until PostgreSQL reports the other session as blocked.
*Tables in the [engineering notes](../engineering-notes/).*

**What happens to money you cannot match?**
It goes to a suspense account in the same transaction that quarantines the event, once for each capture and not for each webhook. When the payment is found, the money moves there. The hard part is a payment that is being registered at that moment: there is no row to lock, so I take an advisory lock on its business key. Refunds and other currencies are only listed, not booked.
*[Note 0008](../engineering-notes/0008-suspense.md)*

**And money that nobody owes you?**
An operator closes its event, and the suspense entry is reversed on that day. The money leaves only with the last open event about the capture, so tidying up a duplicate cannot remove real money. Two operators closing the last two events at once would each see the other one as open, so both decide after the same advisory lock.
*[Note 0009](../engineering-notes/0009-closing.md)*

**How do you know an order adds up?**
The application calculates the total with exact arithmetic, but the database checks it again at commit: the items add up to the total, and the order's payment expects that total, in that currency, for that reference, and was still pending. Items are inserted after the order, so the check is deferred, and each new item queues it again: running it early and adding an item afterwards does not get around it. Two requests with one reference are decided by a unique key, and the loser's payment is rolled back with it.
*[Note 0010](../engineering-notes/0010-orders.md)*

**Why may `orders` read a table of `payments`?**
The check needs the payment's amount, and a copy kept in step by events would be a second truth. The read goes the same way as the Java dependency, `orders` to `payments`, and `payments` never reads `orders`. It is the one exception, and it has its own ADR.

**What would you do before real use?**
TLS and a proxy with limits for slow clients, real accounts with roles, rate limits, reconciliation with the provider, alerting, backups with a tested restore, a load test, and a review by an accountant.

## Words to avoid

| Do not say | Say |
|---|---|
| "exactly once" | "at least once, and the effect is idempotent" |
| "guaranteed delivery" | "15 attempts over about five hours, then an operator" |
| "it scales" | "not measured; workers claim rows in the database, so more instances should be possible" |
| "compliant accounting" | "a simplified double-entry model" |
| "immutable ledger" | "the application cannot change it; the database owner still could" |

## Weak points to know

- A closing cannot be undone, and whether the money really went back is the operator's word.
- If the registered amount was wrong, an operator can accept the captured one, but cannot undo that. A wrong entry can be corrected, one payment at a time.
- Corrections, releases and closings of suspense count on the day they are made. That is my assumption, not an accountant's.
- One operator with one password. No roles, no rate limit.
- The operator decides which seller each item belongs to, and nothing checks it. Seller names that look alike are accepted.
- An order's payment can be accepted at another amount. The books are right, but fulfilment will handle only orders captured at exactly their total.
- Nothing has been measured: no throughput, no latency.
- More than one application instance at the same time has not been tested.
- VAT timing is an assumption and probably the weakest part of the accounting model.
