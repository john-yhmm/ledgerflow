# 0001. Ledger posting and the balance trigger

2026-12-17. Feature LF-002. Status: implemented and tested. Changed by LF-011: the unique key also contains a revision, so that a wrong entry can be reversed and posted again. See [note 0007](0007-corrections.md).

## Problem

Business: if an entry is incomplete, changed afterwards or posted twice, the books are wrong, and nobody can say later what was true.

Engineering: an entry is several rows, so it is wrong until its last row is written. A check per row comes too early, and a check in Java covers only the code that calls it.

## Design

- An entry stores its own total. A constraint trigger compares the debits and the credits with that total.
- The trigger is deferred to the commit. Both tables have it.
- `Journal.append` runs the check early with `SET CONSTRAINTS ... IMMEDIATE`, so that a mistake has a useful stack trace. The check at commit still covers every row inserted later.
- Update, delete and truncate are refused twice: the application has no privilege, and triggers stop the owner.
- `UNIQUE (posting_type, source_id)` allows one capture entry per payment.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Check the balance only in Java | Covers one code path. A script or a bug elsewhere is not stopped. |
| `CHECK` constraint | Sees one row. The rule is about several rows in two tables. |
| Compare debits only with credits | Accepts an entry without lines (0 = 0), and a balanced pair of lines added to a posted entry |
| One row with a debit and a credit account | Balanced by construction and good for high volume. Later entries such as fulfilment have four lines and would become several linked rows. |
| A stored procedure as the only way to post | Strong, and worth it with several writers. Here it would move the posting rules out of Java, where they are easier to test. |

## The mistake that was easy to make

`SUM` over no rows is NULL. `NULL <> 100000` is NULL, and PL/pgSQL treats a NULL condition as false. Without `coalesce`, the trigger accepts an entry that has no debit at all. The first draft of this design had that bug, and a reviewer found it.

## Evidence

Each protection was removed in a copy of the code, and all 116 tests that existed then were run.

| Removed or broken | Tests that failed |
|---|---|
| `coalesce` around the sums | 11 |
| Comparison with the total (debits compared only with credits) | 8 |
| Trigger on `journal_entry` | 4 |
| Trigger on `journal_line` | 2 |
| Deferral to the commit | 40 |
| Truncate protection | 2 |
| Update protection on lines | 3 |
| Unique key per fact | 4 |
| Limit on which columns the application may insert | 1 |
| Early check in `append` | 1 |
| Return to deferred checking afterwards | 1 |
| Refusal to post without a transaction | 1 |
| Bangkok accounting date (UTC used) | 3 |
| Correct sides (debit and credit swapped) | 8 |
| Column privileges in the start-up check | 1 |
| The start-up check itself | 1 |

The race test holds the first posting uncommitted and waits until `pg_stat_activity` shows the second session blocked. Only then does it commit or roll back.

## Limits

- A superuser can switch the triggers off. The owner can disable or drop them.
- A balanced entry can still be wrong. A compromised application could post a false capture; only reconciliation with the provider would show it.
- The trigger runs once per inserted row, so three times for a capture. The cost has not been measured.
- The trial balance reads the whole journal. Not measured either.

## In an interview

"An entry is several rows, so it is unbalanced until the last one is written. That is why the check is deferred to the commit, and why it is in the database: it must hold for every writer. I compare each side with a total stored on the entry, not only with each other. Otherwise an empty entry passes, and someone could add a balanced pair to a posted entry."

Say what is not proven: no accountant reviewed the model, and nothing here has been load-tested.
