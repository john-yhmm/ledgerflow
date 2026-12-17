# 0006. What the independent review found

2026-12-17. Four read-only reviewers (architecture, accounting, security, tests) read the first milestone after all its tests were green. None saw the reports of the others.

**None of them found a way to post a capture twice, to lose an acknowledged webhook, or to get past the signature or the login.** They did find the following. Each point about the behaviour of the application was reproduced against the old code before it was changed.

## Changed in the application

| Finding | Before | Now |
|---|---|---|
| A second capture of a payment at another time | Ignored as a repetition. If the customer was charged twice, nobody would have known. | Quarantined as `SECOND_CAPTURE` and counted in the total |
| An event time that was never set (`0001-01-01`) | Posted with that accounting date, in a ledger that cannot be corrected yet | Quarantined; the database refuses such dates as well |
| Refunds and other unsupported types that carry an amount | Ignored without a trace for the operator | Quarantined as `TYPE_NOT_SUPPORTED` |
| Two payments whose id is unreadable | Counted as one in the total, because SQL treats two NULLs in `DISTINCT` as equal | Counted separately |
| Money that was posted later by a better event | Stayed in the total forever | Left out |
| A sum larger than 64 bits | The whole list answered 500, for good | Works |
| More than 100 quarantined events | Newer ones could not be seen | The list continues with `offset` |
| A connection that dies silently | The thread waited until a restart. There is one thread for notifications. | Gives up after 20 seconds |
| File uploads to the webhook address | Written to disk before any check | Refused by their type |
| A delivery that succeeds after the event was given up | Stayed DEAD | Becomes PUBLISHED |
| A long queue and a slow merchant at shutdown | Could take several minutes | A run ends after 5 seconds |
| Audit log | The application could read it and never did | Insert only |
| `scripts/simulator.sh`, `scripts/api.sh` | Showed secrets in the process list for a moment; could be tricked into sending the password to another host | Fixed |

**The most important one is a change of a rule.** "A repeated capture is ignored" was part of the approved design. It is still true for the same capture reported twice. It is no longer true for a capture at another time.

## Changed in the tests

The test reviewer looked for wrong changes that no test would notice. Two would have damaged the books:

1. Book a capture on the day we **received** the event instead of the day it happened.
2. Find the payment by its id **without the provider**, so that one provider's event captures another provider's payment.

Both are caught now, as are the others that were reported. For this, 39 changes were made one at a time in a copy of the code:

- 38 are noticed by at least one test. Two of them only after a second look: the first version of the new tests for leaked database details and for uploads did not test what its name said.
- 1 is not: removing `ORDER BY` when an event is claimed. PostgreSQL reads these rows through a sorted index, so the order stays the same. The clause stays, because nothing guarantees that index.

`feature-list.json` now names the test method that proves each acceptance step, or says that it was checked by hand. Before, a feature counted as proven if any test of a listed class had run.

## Not changed, and why

| Suggestion | Reason |
|---|---|
| Remove `paymentVersion` from the notification | With one notification per payment it has no use yet. It is part of the published contract and needed as soon as there is a second event, for example a refund. The owner may decide otherwise. |
| Show money that is still waiting for its payment | It is in the books or in quarantine after 31 minutes at the latest, and the age metric shows it. Documented. |
| A way to close quarantined events | Right, but a new feature with its own rules. Added as LF-025. |
| Separate operating-system users for the application and the owner password | Not worth it on one developer's machine. The threat model now says what this means. |

## What to learn from it

- Green tests and a removal exercise are not enough. I had removed the protections **I** had thought of. The reviewers asked what I had not thought of.
- "Ignore duplicates" sounds safe. With money, the question is always: how do I know that it is a duplicate?
- A number that should reassure an operator, such as a total, needs the same care as the ledger itself.
