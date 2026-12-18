# 0009. Closing what will never be processed

2026-12-18. Feature LF-025. Status: implemented and tested.

## Problem

Business: hopeless events stayed in the operator's list, and their money stayed in suspense. A list that never empties is not read.

Engineering: let a person end an event, take its money out of the books exactly once, and not lose money that another event still asks about.

## Design

[ADR 0014](../architecture/adr/0014-close-quarantined-events.md) explains the decision. A payment nobody registered, captured on 1 December, closed on 10 December because the provider says it was a test:

| Entry | Debit | Credit | Counts on |
|---|---|---|---|
| Unmatched capture | 1100 1,000.00 | 2900 1,000.00 | 1 December |
| Its reversal | 2900 1,000.00 | 1100 1,000.00 | 10 December |

If the payment is registered and the provider reports the capture again on 18 December, it is posted then, 1100 debit, 2100 credit, counting on 18 December. On 1 December, 1100 would show the money twice until the 10th.

| What happens | Result |
|---|---|
| Two events about one capture, the first closed | The money stays; the second event still asks about it |
| The second closed | The money leaves |
| Both closed at the same moment | It leaves once |
| Closing a refund, a dollar report or another capture of the payment | The money in suspense is not touched |
| The commit fails | Nothing saved, the request can be repeated |
| Two closings, or closing and requeue, at once | One wins, the other gets 409 |

## The race

| | Operator A, event 1 | Operator B, event 2 |
|---|---|---|
| 1 | Closes event 1, not committed | Closes event 2, not committed |
| 2 | Event 2 is open: the money stays | Event 1 is open: the money stays |

Both commit. The money is in suspense, and no event asks about it any more. Locking the events does not help, because each locks a different one. Both therefore take the advisory lock on provider and payment id first, which booking already uses, and decide in the statement after it. With the lock taken too late on purpose, two tests failed: the money stayed in suspense, and in the other order it left while another event was being quarantined.

## What the review changed

Four read-only reviewers found no blocker.

| Finding | Before | Now |
|---|---|---|
| Finding other open events, with 1,030,000 stored webhooks | 980 ms for the query, about 500 ms for a closing, growing with the inbox | 0.4 ms and about 75 ms, with a partial index |
| A caller without the event lock | Could close an event that is being processed | Refused by `markClosed` and by a trigger |
| The time of the quarantine | Overwritten by the closing | Kept; the closing time is in the audit row |
| The day of a capture after a closing | Shown only for a closing on the same day | Checked against a closing on another day, and in the test checker's own tests |
| An impossible time, a dollar report, an ignored event, JSON only | Not tested | Tested |

The times were measured once, on the developer's machine with PostgreSQL 18.7 in Docker, while other tests were running. They show the size of the difference and nothing more.

**Not changed:**

| Suggestion | Reason |
|---|---|
| Count unread events of the provider as open | If such an event is about another payment, money stays in suspense with nobody asked about it. An unread event becomes a late report instead, which is tested. |
| Reasons that look empty, such as a zero-width space | True for every operator endpoint. A change of its own. |
| A list of closed events in the API | A limit of the plan. The runbook has a query. |
| A database check for the day of a capture after a closing | Belongs to closing periods, which do not exist yet |
| Log after the commit | Same as acceptance and correction. The audit row is the record. |

## Evidence

- 26 changes to the code and the migration, one at a time in a copy. 24 were noticed. Comparing the currency was not, because only the list differed and no test looked at a dollar report beside a baht one; a test does now, and it fails without the comparison. Marking the event before taking the lock makes no difference, because the decision is made after the lock either way.
- The protections added after the review each have a test that fails without them, checked once by hand.
- A throwaway database with events quarantined on the version of `main`, upgraded to `V18` and closed through the API: 1100 went from 1,900.00 to 500.00 and 2900 from 1,400.00 to 0, each reversal on the day of closing. A late report was marked and not booked; accepted afterwards, it counted on that day.

## Limits

- A wrong closing cannot be undone. A real capture comes back only if the payment can still be registered and the provider reports it again under a new delivery id.
- Whether the money went back is the operator's word. Reconciliation would check it.
- Closed events are not in the API.
- A refund is booked as the reversal of the suspense entry. No accountant has reviewed that, nor the day of closing.
