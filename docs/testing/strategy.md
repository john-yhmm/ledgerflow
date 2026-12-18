# Testing strategy

## Levels

| Level | Runs in | Covers |
|---|---|---|
| Unit (`*Test`) | `verify.sh quick` and `full` | State table, posting lines, money, signatures, retry delays |
| Structure (`*Test`) | `verify.sh quick` and `full` | Module boundaries, rules for tests |
| Database (`*IT`) | `verify.sh full` | Constraints, privileges, transactions, races, HTTP endpoints |
| Crash (`*IT`) | `verify.sh full` | The packaged application as a separate process, killed and restarted |

Database behaviour is always tested on a real PostgreSQL of the version we use, started by Testcontainers.

## Rules

1. **Never put `@Transactional` on a database test.** It rolls back at the end, so the balance trigger, which fires at commit, would never run. The test would pass without testing anything. A structure test enforces this.
2. **Connect as `ledgerflow_app`.** The container's default user is a superuser and would hide a missing grant. `asSuperuser` in `DatabaseTest` is for what the application may not touch: reading the audit log, or giving a row an old date.
3. **A rejection test names its reason.** It checks the SQL state and the constraint, and has a valid twin that succeeds. Otherwise a typing error also counts as "rejected".
4. **Background workers are off in tests.** Tests call one step at a time. Only the tests that start the packaged application poll.
5. **Do not weaken a test to make code pass.** If the test is wrong, say why before changing it.
6. **Build test secrets from readable text** with `SimpayWebhook.secretOf`. Never write out a value that looks like a real key. GitHub reports it, and false alarms make it easy to miss a true one.

## Race tests

Starting twenty threads and hoping they collide proves little. Each race test forces the overlap:

1. The test opens its own connection and takes the lock both workers need.
2. It starts the workers.
3. It waits until `pg_stat_activity` reports them as waiting for a lock, and fails if they never do.
4. It releases the lock and checks the result.

For each protection, the test has been seen to fail with the protection removed. The results are in the engineering notes.

## Independent checks after every database test

`LedgerOracle` reads the tables with its own SQL, as superuser, without using application code:

- Every entry balances and equals its total.
- Every current capture entry has exactly one debit on 1100 and one credit on 2100. An entry is current if nothing has reversed it.
- The entries of a fact are numbered without gaps, and an entry and its reversal cancel out.
- Every current suspense entry has one debit on 1100 and one credit on 2900, names no payment, and belongs to one open row in `unmatched_capture`.
- Money in suspense has an open event that reports it. Money that left suspense has a captured payment or an audited closed event behind it.
- There are exactly as many corrections and releases from suspense as the test declared. A test that declares nothing expects none.
- A payment is captured with another amount than registered only if an operator accepted exactly that report.
- A payment is CAPTURED exactly when it has one current capture entry and one outbox event, with the same amount and time. The accounting date is checked for first postings, also for those that came from suspense or after a closing; corrections have tests of their own.
- The balances of 1100, 2100 and 2900 equal the literal numbers the test declared.

The last check matters most. The others compare the system with itself, so they would all pass on a system that does nothing or that swaps the two accounts. A separate test corrupts data on purpose to show that each check can fail.

## Failure catalogue

| Failure | Expected result |
|---|---|
| Same webhook twice, one after the other or at once | One inbox row, one entry |
| Second webhook id for the same capture | One entry, second event IGNORED |
| Any order of authorized, failed, captured | CAPTURED, one entry |
| Amount differs | QUARANTINED, one suspense entry |
| Currency differs | QUARANTINED, no entry, shown as not in the ledger |
| The same unmatched capture in two webhooks | One suspense entry |
| Unmatched capture, registered late | Released and captured, 2900 is empty again |
| Payment registered and captured while its money goes to suspense | The money is booked once |
| Booking to suspense fails every time | QUARANTINED, no entry, shown as not in the ledger |
| Another amount accepted; repeated; two at once | One capture with that amount, 409 for the others |
| Second capture of a payment at another time | One capture entry, second event QUARANTINED, its money in suspense |
| Same payment id at another provider | The other provider's payment is not touched |
| Unreadable JSON, decimal amount, missing or future time | QUARANTINED |
| Webhook before the payment is registered | Retried, then captured |
| Commit fails | Nothing saved, attempt counted, retry succeeds |
| Wrong entry, corrected by an operator | Reversal and new entry; the balances are right |
| Correction repeated, or two at once | One correction, 409 for the other |
| Commit of a correction fails | Nothing saved, can be repeated |
| Process killed during processing | Nothing saved, retry after restart succeeds |
| PostgreSQL freezes, or all connections are in use | 503, nothing acknowledged, threads come back by themselves |
| Merchant holds a notification | Other payments are still captured |
| Merchant returns 500, times out, or drops the reply | Sent again with the same id |
| Attempts used up | QUARANTINED or DEAD, visible, can be requeued |
| Event closed | CLOSED, out of the list and the totals, audited; its money leaves suspense with the last open event about it |
| Two closings, or closing and requeue, at once | One wins, 409 for the other |
| The last two events about a capture closed at once | The money leaves suspense once |
| Closing and booking the same capture at once | The money is never lost or counted twice |
| Commit of a closing fails | Nothing saved, can be repeated |
| A closed capture reported again | Marked and not booked; if its payment is captured after all, it counts on that day |
| Order with items from several sellers | One order, one payment for its total, two audit rows, one transaction |
| Same order reference or payment id twice, also at once | One order and one payment, 409 for the other |
| Unknown seller or provider, empty or 101 items, total beyond 64 bits, unreadable text | 400 or 409, nothing stored |
| Audit row or commit of an order fails | Neither order nor payment stored; the order can be created again |
| Order inserted by hand that does not add up, takes over another payment, or is changed later | Refused by the database with its constraint name, as the application and as the owner |
| Operator request body larger than 256 KiB, declared or sent in chunks | 413 or 400, nothing read past the limit |

## Performance

Not tested yet, so no number may be quoted. When it is, the note must state the hardware, data volume, load shape and what was measured, and the tool will be k6.

## Known limits of these tests

- The test container runs PostgreSQL with `fsync` off. Killing the application proves nothing about losing power on the database server.
- The crash tests kill the application at two chosen points: inside the processing transaction, and after the merchant received a notification. The other points rest on PostgreSQL's transaction guarantees and on the commit-failure test.
- After a kill, the tests do not wait a minute for the claim to expire. They make the row due by hand.
- `verify.sh` can be fooled by someone who edits its reports. Run it yourself before accepting a feature.
- Some acceptance steps were checked by hand and not by a test. `feature-list.json` says which, and `verify.sh` prints how many.
