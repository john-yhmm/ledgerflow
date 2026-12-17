# 0007. Correcting a wrong entry

2026-12-17. Feature LF-011. Status: implemented and tested.

## Problem

Business: a release books captures to the wrong accounts. The entries cannot be changed, and that is right, but the books must become correct again and everybody must be able to see what happened.

Engineering: allow a second posting for the same payment without ever allowing the same money to count twice.

## Design

[ADR 0012](../architecture/adr/0012-number-the-entries-of-a-fact.md) explains the numbering and what was rejected. Debit and credit swapped on 1 December, corrected on 17 December:

| Revision | Debit | Credit | Counts on |
|---|---|---|---|
| 1 | 2100 1,000.00 | 1100 1,000.00 | 1 December |
| 2, reversal | 1100 1,000.00 | 2100 1,000.00 | 17 December |
| 3 | 1100 1,000.00 | 2100 1,000.00 | 17 December |

`CaptureCorrection` is one transaction: lock the payment, compare the entry with what the posting rules give today, post the reversal and the new entry, write the audit row.

| What happens | Result |
|---|---|
| The process dies, or the commit fails | Nothing is saved. Send the request again. |
| The answer is lost | The second request finds a correct entry and gets 409 |
| Two operators at the same moment | The second one waits for the payment, then gets 409 |
| Some code forgets to lock the payment | The unique key refuses the second correction |
| The posting rules are still wrong | The entry agrees with them, so 409. Deploy the fix first. |

## The mistake that was easy to make

The first version of the mirror trigger compared only the lines. A comment explained why the totals need no comparison: a line added later would make its entry unbalanced. Three of the four reviewers found the flaw. Any writer can run one deferred check early:

```sql
-- revision 2 has the total 100,500 and, so far, two lines of 100,000 that mirror revision 1
SET CONSTRAINTS ledger.journal_entry_reversal_is_mirror IMMEDIATE;  -- passes
-- now add a balanced pair of 500 and commit: balanced, but no mirror
```

Six such sequences are tests now. `V12` requires that the reversal is complete when it is checked. **A deferred constraint runs at the commit at the latest, not only at the commit.**

## What else the review changed

| Finding | Before | Now |
|---|---|---|
| The wrong entry lies in the future | The correct entry was dated into the future as well | Each entry has its own limit |
| Corrections on a past day | Prevented only by Java | Refused by PostgreSQL |
| A release that writes the lines in another order | Every older entry would have looked wrong | The order does not matter |
| The date of a real correction | Tested only with a date handed in by the test | Tested through the ledger with a fixed clock |
| Correcting a corrected entry | Tested only with SQL | Tested through the API |
| Wrong payment on the lines | Corrected, but not visible in the history | The history shows the payment of each line |

Two tests of the date rule were changed, because the rule itself was wrong: they expected both entries on the same day in every case.

**Not changed:**

| Suggestion | Reason |
|---|---|
| Correct an entry whose only mistake is its day | A correction counts today, so it could not put the entry on the right day either. The limit is fixed by a test. |
| Repair a history that ends with a reversal | The application never writes one. The [runbook](../operations/runbook.md#a-ledger-entry-is-wrong) says how to recognise it. |
| A clear answer instead of a plain 500 when the database is slow | Right, but it concerns every operator endpoint. Listed as a known problem. |

## Evidence

- 54 changes to the migrations and the code, made one at a time in a copy. 53 are noticed by at least one test. Seven of those were noticed only after I had added cases.
- One is not noticed: looking only for lines of the reversal that the original lacks. The other direction cannot pass anyway, because such an original does not balance.
- Upgrade of a database with 500 entries to `V12`: no posted value changed.
- By hand in a throwaway copy, with the version before the review fixes: captured on the old version, upgraded, swapped the accounts as superuser, corrected through the API. 1100 and 2100 went from -1,000.00 to 1,000.00.

## Limits

- One payment at a time. After a bug with many wrong entries, somebody has to write a loop around the endpoint.
- The payment is believed. If its amount or time is wrong, the new entry is wrong as well.
- A compromised application can also reverse a real entry, without an audit row.
- The process was not killed during a correction. That case rests on the commit-failure test and on PostgreSQL.
- The correction day across a month or year end is an assumption. No accountant has reviewed it.

## In an interview

"I never edit a posted entry. The entries of each fact are numbered, and a foreign key makes it impossible to post a replacement before the reversal exists. A correction takes no accounts or amounts. It recalculates the entry from the payment and compares, which also makes it safe to repeat."

Good follow-up to offer: the reviewers got around my first trigger with `SET CONSTRAINTS`.
