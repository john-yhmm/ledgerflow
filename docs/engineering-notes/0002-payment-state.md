# 0002. Payment state that does not depend on event order

2026-12-17. Feature LF-003. Status: implemented and tested. Changed after the review: a second capture at another time is no longer ignored. See [note 0006](0006-review.md).

## Problem

Business: the provider may report "authorized", "failed" and "captured" twice, late or in the wrong order. Whatever the order, a captured payment must end as captured, and must be posted once.

Engineering: "the last event wins" makes the result depend on network timing. So does a strict workflow that refuses an event because another one has not arrived yet.

## Design

The states have a rank: PENDING, AUTHORIZED, FAILED, CAPTURED. An event can only raise the payment to a higher rank. The state is therefore the highest rank reported so far. A maximum gives the same result in any order and with any repetition.

`Payment.apply` returns one of four outcomes:

| Outcome | Meaning | What the caller will do (LF-005) |
|---|---|---|
| `CHANGED` | The rank went up | Store it; if it is now CAPTURED, post the entry and write the outbox event |
| `UNCHANGED` | Repeated or outdated | Nothing |
| `WRONG_AMOUNT` | Captured with another amount or currency | Quarantine it for a person |
| `SECOND_CAPTURE` | Captured before, at another time | Quarantine it for a person |

Because CAPTURED is the highest rank, a payment can become CAPTURED only once. That is what allows the ledger posting to hang on this one transition.

## Alternatives rejected

| Alternative | Why not |
|---|---|
| Last event wins | A late "failed" would overwrite a capture |
| Order by the provider's timestamp | Needs trustworthy, unique timestamps, and every earlier event stored and replayed |
| Allow only PENDING → AUTHORIZED → CAPTURED and refuse the rest | A capture that arrives first would be refused or wait for an event that may never come |
| Treat `failed` as final | The same events in another order would give another ledger, and real captured money would be missing from the books |

## Registration

The expected amount is what a capture is compared with, so it is protected: the application role has no privilege to change it. A duplicate registration is decided by the unique constraint alone. Checking first and inserting afterwards leaves a gap in which two requests both pass the check.

JSON is read strictly. With the defaults, `100000.99` and `"100000"` both become `100000`, and of two equal keys the last one wins.

## Evidence

Each rule was removed or broken in a copy of the code, and all tests were run.

| Removed or broken | Tests that failed |
|---|---|
| FAILED ranked above CAPTURED | 4 |
| Last report wins | 5 |
| `failed` treated as final | 3 |
| Amount not compared | 5 |
| Currency not compared | 4 |
| Repeated capture reported as a change | 4 |
| Unique constraint | 2 |
| Column limits on updates | 5 |
| `coalesce` in the reason check | 1 |
| Decimals refused | 2 |
| Text refused as a number | 1 |
| Duplicate keys refused | 1 |
| Unknown fields refused | 1 |
| Transaction around registration | 19 |
| Conflict answer limited to the one constraint | 0, then 1 after a missing test was added |

The last row is why this exercise is worth doing: every test was green, and one wrong change would still have gone unnoticed.

`PaymentStateTest` covers every combination of state and event and all 363 sequences of one to five events.

## Limits

- `apply` is correct only while the caller holds the payment's row lock. Nothing in this class can enforce that. LF-005 has to take the lock and prove it.
- After `failed`, a new `authorized` is ignored, so the payment shows FAILED until the capture arrives.
- One full capture per payment. Partial captures would need amounts in the state, not only a rank.
- `failed` not being final is an assumption, taken from how Stripe PaymentIntents behave.

## In an interview

"I cannot control the order of webhooks, so I made the order irrelevant. States have a rank and a payment only moves up. The final state is the maximum, and a maximum does not care about order or duplicates. CAPTURED is the top rank, so that transition happens once, and the ledger posting hangs on it."
