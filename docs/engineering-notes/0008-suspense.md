# 0008. Money that nobody can match

2026-12-17. Feature LF-012. Status: implemented and tested.

## Problem

Business: the provider holds money that our books do not show. Nobody looks for money that is missing from a report without a trace.

Engineering: book it at once, exactly once, although several webhooks may report it and its payment may be registered at any moment.

## Design

[ADR 0013](../architecture/adr/0013-book-unmatched-captures-to-suspense.md) explains the decision. THB 1,000.00 was registered, the provider captured 900.00 on 1 December, and an operator accepts that on 17 December:

| Entry | Debit | Credit | Counts on |
|---|---|---|---|
| Unmatched capture | 1100 900.00 | 2900 900.00 | 1 December |
| Its reversal | 2900 900.00 | 1100 900.00 | 17 December |
| Payment capture | 1100 900.00 | 2100 900.00 | 17 December |

| What happens | Result |
|---|---|
| Booking fails | The event is tried again. After the last attempt it is quarantined without an entry, and its amount is in `capturesNotInLedger`. |
| A release fails at the commit | The money stays in suspense, the next attempt works |
| An acceptance is repeated, or two arrive at once | One is made, the other gets 409 |
| The right amount arrives before the acceptance | 409. The 900.00 are other money then. |

## The race

| | Worker A, first webhook | Worker B, second webhook |
|---|---|---|
| 1 | Last attempt, finds no payment | |
| 2 | Books to suspense, not committed | |
| 3 | | The payment is registered |
| 4 | | Captures it, sees nothing in suspense |

Both commit, and the money is in the books twice. Forced without the lock, exactly that happened. A row that does not exist cannot be locked, so both first take an advisory lock on provider and payment id.

## The mistake that was easy to make

The first version asked: does this report have a *usable* time? If not, it matched by payment and amount alone. That treated "no time" and "a time in the year 2999" alike. Two charges with two impossible times were then both released by one good capture: THB 2,000.00 left suspense, and 1,000.00 was booked. Three of four reviewers found it.

The contract had the answer all along: the same capture always has the same time. **"Unknown" and "wrong" are different things.** Code, unique key and the operator's list now use one rule. Before, each had its own.

## What else the review changed

| Finding | Before | Now |
|---|---|---|
| A second charge whose booking failed | In neither total, because the payment was captured with the same amount | Shown as not in the ledger |
| The operator confirms an amount | Saw only the reported one | The list also shows the registered amount |
| The total in the list, with 30,000 quarantined events | 51 s, so the request would have failed after 15 s | 0.4 s |
| Captured amount and release | Could be changed again by the application | Decided once, checked by a trigger |
| Payment lock, counting rules of the list | No longer proven by any test, because the new lock and the suspense account came first | Proven again |

The two times were measured once, on the developer's machine with PostgreSQL 18.7 in Docker, while other tests were running. They show the size of the difference and nothing more.

**Not changed:**

| Suggestion | Reason |
|---|---|
| Tie "no payment on the line" to the posting type | Needs another trigger. The database checks the account, and the test checker the rest. |
| A clear message when the old version runs on the new schema | The application has to be stopped for a migration. The [migration policy](../database/migrations.md) says so now. |

## Evidence

- 74 changes to the migrations and the code, one at a time in a copy. Each is noticed by at least one test, except one: releasing money a second time, which cannot happen because a payment is captured only once. 13 were noticed only after I had added tests.
- Two early runs showed more than 20 wrong failures. The cause was my tool, which reused old compiled classes. It now builds from scratch every time.
- Upgrade to `V15` of a throwaway database with 500 payments: no posted line and no registered amount changed, and the captured amounts were filled in. `V16` ran on 30,000 unmatched captures.
- By hand in a throwaway copy, before the review fixes: captures quarantined on the old version, upgraded, requeued, registered late, accepted. 2900 went from 0 to 1,600.00 and back to 0.
- By hand with the final version: a wrong amount in suspense, accepted, and a late registration.

## Limits

- Second charges and captures without a readable payment stay in suspense. Closing them is LF-025.
- A capture for an unregistered payment is in neither place while it is tried again, for up to about 31 minutes.
- An acceptance cannot be undone.
- Events quarantined before the upgrade are booked by a requeue and not by themselves.
- The process was not killed while booking to suspense. That case rests on the commit-failure test and on PostgreSQL.
- No accountant has reviewed the entries or the day of release.

## In an interview

"Money I cannot match goes to a suspense account in the same transaction that gives up on it. The unit is the capture and not the webhook. The hard part is a payment that is being registered right now: there is no row to lock, so I take an advisory lock on its business key."

Good follow-up to offer: the difference between a missing and an impossible time, and how the review found it.
